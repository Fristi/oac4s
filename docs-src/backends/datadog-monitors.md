# Datadog monitors

`alerts-datadog` renders alerts as Datadog monitors, built with the official
[datadog-api-client](https://github.com/DataDog/datadog-api-client-java) models. It assumes metrics reach Datadog
over OTLP (Datadog Agent or exporter) with default settings: names are kept as defined, attributes become tags,
counters become `count` metrics and histograms distributions.

```scala
libraryDependencies += "oac4s" %% "alertsdatadog" % "@VERSION@"
```

## Alerts used on this page

```scala mdoc:silent
import oac4s.{Buckets, CounterDef, GaugeDef, HistogramDef, LabelCodec, StringValued, ValueKind}
import oac4s.alerts.*
import oac4s.alerts.datadog.*
import oac4s.filter.*
import scala.concurrent.duration.*

enum Handler derives LabelCodec:
  case InvoiceEventHandler, RefundEventHandler

enum Outcome(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok     extends Outcome("ok")
  case Failed extends Outcome("failed")

object Results extends CounterDef[Long]("billing.webhook_result", ValueKind.LongKind):
  val handler = label[Handler]("handler")
  val outcome = label[Outcome]("outcome")

object Latency
    extends HistogramDef[Double]("billing.webhook_duration", Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("s"))(0.1, 0.3, 1.0)):
  val handler = label[Handler]("handler")

object QueueDepth extends GaugeDef[Long]("billing.queue_depth", ValueKind.LongKind):
  val handler = label[Handler]("handler")

val inv = Results.handler === Handler.InvoiceEventHandler

val failureRate = Alert.Ratio.unsafeFrom(
  id          = "failure-rate",
  description = "Invoice failure rate",
  signal      = Signal.ratio(Results)(base = inv, subset = Results.outcome === Outcome.Failed),
  window      = 15.minutes,
  warning     = Some(Percent(2)),
  critical    = Percent(5),
  minEvents   = Some(20)
)

val p99 = Alert.Measure.unsafeFrom(
  id          = "p99",
  description = "p99 latency",
  signal      = Signal.quantile(Latency)(0.99, Latency.handler === Handler.InvoiceEventHandler),
  window      = 5.minutes,
  warning     = Some(0.5),
  critical    = 2.0
)

def query(a: Alert): String = DatadogQuery.query(a).fold(e => s"Left($e)", identity)
```

## The renderer

```scala mdoc:silent
val renderer = DatadogMonitorRenderer(tags = List("service:billing"))
```

| Parameter | Default           | Meaning |
|-----------|-------------------|---------|
| `tags`    | `Nil`             | Tags added to every monitor. |
| `message` | `_.description`   | The notification text per alert, e.g. to append `@slack-...` handles. |

- `render(group, alerts): Either[List[String], List[DatadogAlert]]` renders a group; any alert Datadog can't express
  makes it a `Left` with one message per failing alert.
- `alert(group, alert): Either[String, DatadogAlert]` renders one.
- `DatadogMonitorRenderer.toJson(monitor)` is the body for `POST /api/v1/monitor`.

```scala mdoc:invisible
val mapper = com.datadog.api.client.JSON.getDefault.getMapper
def pretty(json: String): String = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(mapper.readTree(json))
```

```scala mdoc:silent
val rendered = renderer.render("billing", List(p99)).toOption.get
val json     = DatadogMonitorRenderer.toJson(rendered.head.signal)
```

`json`, pretty-printed:

```scala mdoc
println(pretty(json))
```

Each alert is one `query alert` monitor carrying both thresholds:

| Field        | Value |
|--------------|-------|
| `name`       | `[<id>] <description>` |
| `message`    | `message(alert)` |
| `query`      | the signal compared with the critical threshold |
| `tags`       | `alert_id:<id>`, `alert_group:<group>`, the alert's `labels` as `k:v`, then `tags` |
| `options.thresholds` | `critical` and `warning` |
| `options.on_missing_data` | from `onMissingData` |
| `options.require_full_window`, `include_tags` | `false`, `true` |

`pendingFor` is not rendered.

## Queries

```scala mdoc
query(failureRate)
query(p99)
query(Alert.Count.unsafeFrom("errors", "errors", Signal.count(Results)(Results.outcome === Outcome.Failed && Results.handler.in(Handler.InvoiceEventHandler, Handler.RefundEventHandler)), 1.hour, critical = 5))
query(Alert.Ratio.unsafeFrom("slow", "slow", Signal.fractionAbove(Latency)(0.3, Filter.All()), 5.minutes, critical = Percent(10)))
query(Alert.Measure.unsafeFrom("mean", "mean", Signal.mean(Latency)(Filter.All()), 10.minutes, critical = 1.0))
query(Alert.Measure.unsafeFrom("max", "max", Signal.max(Latency)(Filter.All()), 30.minutes, critical = 1.0))
query(Alert.Level.unsafeFrom("depth", "depth", Signal.last(QueueDepth)(Filter.All()), 5.minutes, critical = 100L))
```

| Signal          | Datadog query |
|-----------------|---------------|
| `count`         | `sum(last_15m):default_zero(sum:m{tags}.as_count())` |
| `ratio`         | `sum(last_15m):sum:m{base,subset}.as_count() / sum:m{base}.as_count()` |
| `quantile`      | `percentile(last_5m):p99:h{tags}` (p50, p75, p90, p95, p99 only) |
| `fractionAbove` | `sum(last_5m):count(v: v>0.3):h{tags}.as_count() / count:h{tags}.as_count()` |
| `mean`          | `sum(last_5m):sum:h{tags}.as_count() / count:h{tags}.as_count()` |
| `max`           | `max(last_30m):max:h{tags}` |
| `last`, `avgOverTime`, `maxOverTime`, `minOverTime` | `last(...):sum:`, `avg(...):sum:`, `max(...):max:`, `min(...):min:` |
| composites      | the formula over the leaves' queries, see [Composite signals](/alerts/composite-signals) |

- Filters become the tag scope: `{*}` for `Filter.All()`, `k:v`, `!k:v`, `k IN (a,b)`, joined with `AND`.
- Tags are normalised like Datadog does: lower case, characters outside `[a-z0-9_\-:./]` replaced by `_`
  (`InvoiceEventHandler` becomes `invoiceeventhandler`).
- Windows are whole minutes: `last_15m`, `last_1h`, `last_1d`.
- On a histogram, `count` and `ratio` count observations (`count:h{...}`).
- Up-down counters are queried as gauges, which needs cumulative temporality (the OTLP default); delta temporality
  would turn them into counts.

`DatadogQuery.signal(signal, window)` gives the signal part alone, `DatadogQuery.gate(alert)` the
[minEvents gate](#minevents-signal-gate-and-composite).

## Grouping and missing data

`groupBy` adds ` by {k1,k2}` to every space aggregation, and `onMissingData` sets the monitor's `on_missing_data`
(replacing `notify_no_data`, which Datadog rejects next to it):

| `onMissingData` | `on_missing_data`            | counts |
|-----------------|------------------------------|--------|
| `Default`       | `default`                    | wrapped in `default_zero(...)` |
| `Resolve`       | `resolve`                    | no default |
| `ShowNoData`    | `show_no_data`               | no default |
| `NotifyNoData`  | `show_and_notify_no_data`    | no default |

```scala mdoc
query(Alert.Ratio.unsafeFrom(
  "rate-by-handler", "failure rate per handler",
  Signal.ratio(Results)(Filter.All(), Results.outcome === Outcome.Failed), 15.minutes,
  critical = Percent(5), groupBy = List(Results.handler)))
query(Alert.Count.unsafeFrom(
  "errors-nodata", "errors", Signal.count(Results)(Results.outcome === Outcome.Failed), 1.hour,
  critical = 5, onMissingData = OnMissingData.NotifyNoData))
```

## minEvents: signal, gate and composite

Datadog queries can't be gated on a second condition. So an alert with `minEvents` (`Ratio`, `Measure`) is split
into three monitors: a silent `signal` monitor, a silent `gate` monitor (enough base events), and a notifying
composite `signal && gate`.

```scala mdoc:silent
val split = renderer.alert("billing", failureRate).toOption.get
```

```scala mdoc
split.signal.getName
split.gate.map(_.getQuery)
split.composite(11L, 12L).map(_.getQuery)
```

A `DatadogAlert` has `alertId`, `signal`, `gate: Option[Monitor]` and `composite(signalId, gateId)`. Composites refer
to monitors by id, which Datadog only assigns on creation: create `signal` and `gate` first, then the composite with
their ids. Without a gate, `signal` notifies itself and `composite` returns `None`.

```scala mdoc:compile-only
import com.datadog.api.client.ApiClient
import com.datadog.api.client.v1.api.MonitorsApi

val api = MonitorsApi(ApiClient.getDefaultApiClient)

renderer.render("billing", List(failureRate, p99)).foreach(_.foreach { a =>
  val signal = api.createMonitor(a.signal)
  a.gate.foreach { g =>
    val gate = api.createMonitor(g)
    a.composite(signal.getId, gate.getId).foreach(api.createMonitor)
  }
})
```

## What Datadog rejects

Alerts that are valid in the model but that Datadog can't express come back as `Left`:

- quantiles other than p50, p75, p90, p95 and p99,
- windows that aren't whole minutes,
- a warning threshold beyond the critical one (above it for `Above`, below it for `Below`),
- composites mixing time aggregations (e.g. a count and a max).

```scala mdoc
renderer.render("g", List(
  Alert.Measure.unsafeFrom("p42", "p42", Signal.quantile(Latency)(0.42, Filter.All()), 5.minutes, critical = 1.0),
  Alert.Count.unsafeFrom("odd", "odd", Signal.count(Results)(Filter.All()), 90.seconds, critical = 1),
  Alert.Count.unsafeFrom("inv", "inv", Signal.count(Results)(Filter.All()), 5.minutes, critical = 1, warning = Some(5)),
  p99
))
```

## Accuracy

Datadog computes percentiles from DDSketch (about 1% relative error) instead of buckets, so quantile values can
differ slightly from the [testkit](/testing/testkit), which follows PromQL's `histogram_quantile`. `max` is exact on
distributions, while Prometheus only knows it to bucket resolution; thresholds on bucket bounds make both agree
(see [Signal.max](/alerts/grouping-missing-data#signal-max)).

## Validating against Datadog

`DatadogValidateSuite` checks every rendered test monitor (signal and gate monitors) against
`POST /api/v1/monitor/validate`, which creates nothing. It only runs with credentials set:

```sh
export DD_API_KEY=...
export DD_APP_KEY=...
export DD_SITE=datadoghq.eu   # optional, for sites other than US1
sbt "alertsDatadog/testOnly oac4s.alerts.datadog.DatadogValidateSuite"
```

`DatadogRenderConformanceSuite` checks offline that every [conformance](/testing/conformance) alert renders.

Worth adding later: `anomalies()` and `forecast()` monitors, and SLO objects with burn-rate alerts.
