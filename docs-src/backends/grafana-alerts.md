# Grafana alert rules

`alerts-grafana` renders alerts as Grafana-managed alert rules, built with the
[Grafana Foundation SDK](https://github.com/grafana/grafana-foundation-sdk). The result is an SDK `RuleGroup`, or its
JSON: the body of Grafana's rule-group provisioning API.

```scala
libraryDependencies += "oac4s" %% "alertsgrafana" % "@VERSION@"
```

## Alerts used on this page

```scala mdoc:silent
import oac4s.{Buckets, CounterDef, GaugeDef, HistogramDef, LabelCodec, StringValued, ValueKind}
import oac4s.alerts.*
import oac4s.alerts.grafana.*
import oac4s.filter.*
import oac4s.promql.PrometheusNaming
import scala.concurrent.duration.*

enum Handler derives LabelCodec:
  case Invoice, Refund

enum Outcome(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok     extends Outcome("ok")
  case Failed extends Outcome("failed")

object Webhooks extends CounterDef[Long]("billing_service.webhook_handler_result", ValueKind.LongKind):
  val handler = label[Handler]("handler")
  val outcome = label[Outcome]("outcome")

object WebhookLatency
    extends HistogramDef[Double](
      "billing_service.webhook_duration",
      Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("s"))(0.1, 0.3, 1.0, 5.0)
    ):
  val handler = label[Handler]("handler")

object Backlog extends GaugeDef[Long]("billing_service.backlog", ValueKind.LongKind):
  val handler = label[Handler]("handler")

val failureRate = Alert.Ratio.unsafeFrom(
  id          = "invoice-webhook-failure-rate",
  description = "Invoice webhook failure rate",
  signal      = Signal.ratio(Webhooks)(Webhooks.handler === Handler.Invoice, Webhooks.outcome === Outcome.Failed),
  window      = 15.minutes,
  warning     = Some(Percent(2)),
  critical    = Percent(5),
  minEvents   = Some(20),
  labels      = Map("team" -> "billing")
)

val failures = Alert.Count.unsafeFrom(
  id          = "webhook-failures",
  description = "Failed webhooks",
  signal      = Signal.count(Webhooks)(Webhooks.outcome === Outcome.Failed),
  window      = 15.minutes,
  critical    = 5,
  pendingFor  = Some(2.minutes)
)
```

## The renderer

```scala mdoc:silent
val renderer = GrafanaAlertRenderer.unsafeFrom(GrafanaDatasource.Prometheus(uid = "prom"), folderUid = "billing")
```

| Parameter    | Meaning |
|--------------|---------|
| `datasource` | The data source every rule queries. Its type fixes the query language. |
| `folderUid`  | UID of the Grafana folder the rules live in. |
| `interval`   | Group evaluation interval, default `1.minute`. Must be whole seconds. |

`GrafanaAlertRenderer.from` returns an `Either` for runtime input:

```scala mdoc
GrafanaAlertRenderer.from(GrafanaDatasource.Prometheus("prom"), "billing", interval = 1500.millis)
```

### Data sources

`GrafanaDatasource` (from the shared `grafana` module, re-exported here) is a sealed trait; its cases fix the query
language. Rules are compiled by a `SignalQuery[D]` instance for the data source type, so an unsupported pairing fails
to compile. Today there is one case: `GrafanaDatasource.Prometheus(uid)`, for any Prometheus-compatible source
(Prometheus, Mimir, Grafana Cloud Metrics), queried with PromQL. SQL sources can be added later as new cases.

```scala mdoc:fail
val ds: GrafanaDatasource = GrafanaDatasource.Prometheus("prom")
GrafanaAlertRenderer.unsafeFrom(ds, folderUid = "billing")
```

### Rendering

```scala mdoc:silent
val group = renderer.render("billing", List(failureRate, failures))   // SDK RuleGroup
val json  = renderer.renderJson("billing", List(failureRate, failures))
```

- `render(group, alerts)` returns the SDK `RuleGroup` (`GrafanaAlertRenderer` is an `AlertRenderer[RuleGroup]`).
- `renderJson(group, alerts)` is its JSON: the body for
  `PUT /api/v1/provisioning/folder/{folderUid}/rule-groups/{group}`.
- `writeTo(path, group, alerts)` writes that JSON to a file.
- `rules(alert)` and `builders(alert)` give one alert's rules, as built `Rule`s or SDK builders to customise.
- `rule(alert, severity, threshold)` and `noDataRule(alert)` build a single rule.

To commit rendered rules and apply them to Grafana, see [Lock dir](/provisioning/lock-dir) and
[Pulumi](/provisioning/pulumi).

## Rule structure

Each threshold becomes one rule, plus a no-data companion for `ShowNoData` / `NotifyNoData`:

```scala mdoc
import scala.jdk.CollectionConverters.*
group.rules.asScala.toList.map(r => r.title -> r.labels.asScala.toMap)
```

| Field          | Value |
|----------------|-------|
| title          | `<id> warning`, `<id> critical`, `<id> no data` |
| uid            | `<id>-<severity>` as a Grafana UID: characters outside `[a-zA-Z0-9-_]` become `_`, longer than 40 chars is truncated and suffixed with a hash |
| labels         | the alert's `labels`, plus `severity` (`warning` / `critical`) and `alert_id` |
| annotations    | `summary` (the description) and `threshold` (with the metric's unit for measures and levels, e.g. `0.5 s`) |
| `for`          | `pendingFor`, `0s` without |
| data           | query `A` (the signal, instant, over `window`) and `B` (a threshold expression on `A`) |
| condition      | `B` |
| execErrState   | `Error` |
| noDataState, missingSeriesEvalsToResolve | from `onMissingData`, see [below](#missing-data) |

Query `B` uses Grafana's reserved expression data source (`__expr__`); `Above` becomes `gt`, `Below` `lt`. The
critical rule of `failures`, as it appears in the `rules` of `renderJson`:

```scala mdoc
println(renderer.rules(failures).head.toJSON)
```

`rules` leaves `ruleGroup` empty; `render` and `renderJson` set it to the group name.

## Queries

Query `A` returns the signal's value per group, and no series for groups that must not be evaluated. A `minEvents`
cutoff gates it: fewer base events return no data, and no data counts as OK.
`oac4s.alerts.grafana.PromQLSignal.query(alert)` gives the critical rule's query:

```scala mdoc
PromQLSignal.query(failureRate)
PromQLSignal.query(failures)
```

Histogram signals become `histogram_quantile(...)` over `_bucket`, `1 - bucket{le=...} / _count`, `_sum / _count`
and `_count`, each gated so windows without observations return no data:

```scala mdoc
def measure(s: Signal.Measure[Double], critical: Double) =
  PromQLSignal.query(Alert.Measure.unsafeFrom("m", "m", s, 5.minutes, critical = critical))

measure(Signal.quantile(WebhookLatency)(0.99, Filter.All()), 2.0)
measure(Signal.mean(WebhookLatency)(Filter.All()), 1.0)
PromQLSignal.query(Alert.Ratio.unsafeFrom("slow", "slow", Signal.fractionAbove(WebhookLatency)(0.3, Filter.All()), 5.minutes, critical = Percent(10)))
```

A max alert asks whether any observation is above the bound, and compares that count with 0:

```scala mdoc
PromQLSignal.query(Alert.Measure.unsafeFrom("max", "max", Signal.max(WebhookLatency)(Filter.All()), 5.minutes, critical = 1.0), 1.0)
```

Level alerts are gated on a series having a value:

```scala mdoc
PromQLSignal.query(Alert.Level.unsafeFrom("backlog", "backlog", Signal.last(Backlog)(Filter.All()), 5.minutes, critical = 100L))
```

`PromQLSignal.query(alert, threshold)` returns a `RuleQuery(expr, threshold)` for any threshold, and
`PromQLSignal.missing(alert)` the companion rule's query. Composite signals are covered in
[Composite signals](/alerts/composite-signals).

### Metric names

Queries use the names Prometheus stores OTLP metrics under (its default `UnderscoreEscapingWithSuffixes`
translation), so they match metrics exported through otel4s: dots become underscores, the unit is appended as a
suffix (`s` to `seconds`, `By` to `bytes`, ...), counters get `_total`, dimensionless (`"1"`) gauges `_ratio`, and
histograms have `_bucket`, `_sum` and `_count` series. `oac4s.promql.PrometheusNaming` exposes the mapping:

```scala mdoc
PrometheusNaming.counterName(Webhooks)
PrometheusNaming.histogramName(WebhookLatency)
PrometheusNaming.levelName(Backlog)
PrometheusNaming.labelName("jvm.memory.type")
```

## Grouping

Grouped alerts become multi-dimensional rules: `sum by (...)`, one alert instance per series `A` returns, each gated
on having data:

```scala mdoc:silent
val perHandler = Alert.Ratio.unsafeFrom(
  id            = "failure-rate-per-handler",
  description   = "Failure rate per handler",
  signal        = Signal.ratio(Webhooks)(Filter.All(), Webhooks.outcome === Outcome.Failed),
  window        = 5.minutes,
  critical      = Percent(5),
  groupBy       = List(Webhooks.handler),
  onMissingData = OnMissingData.NotifyNoData
)
```

```scala mdoc
PromQLSignal.query(perHandler)
```

## Missing data

| `onMissingData` | Rule settings |
|-----------------|---------------|
| `Default`, counts | zero-filled for every expected group (`or (<groups> * 0)`), `noDataState: OK` |
| `Default`, other signals | `noDataState: KeepLast`, missing series keep their state for `GrafanaAlertRenderer.KeepLastEvaluations` (60480) evaluations |
| `Resolve`       | `noDataState: OK`, missing series resolve after 1 evaluation |
| `ShowNoData`    | as `Resolve`, plus a companion rule `<id> no data` labelled `oac4s_state=nodata` and `oac4s_notify=false` |
| `NotifyNoData`  | as `Resolve`, plus a companion rule `<id> no data` labelled `oac4s_state=nodata` |

The companion rule fires once per expected group without data, with `severity=critical`. Grafana can't show a state
without notifying, so `ShowNoData` only adds `oac4s_notify=false` (`GrafanaAlertRenderer.NotifyLabel`) for
notification policies to route on. Both modes need closed `groupBy` labels.

```scala mdoc
renderer.rules(perHandler).map(r => r.title -> r.labels.asScala.toMap)
PromQLSignal.missing(perHandler)
```

## Printing an example rule group

The test sources contain a `printRules` main that prints the rule group JSON for a few billing alerts:

```sh
sbt "alertsGrafana/Test/runMain oac4s.alerts.grafana.printRules"
```

`GrafanaConformanceSuite` runs the backend-neutral [conformance scenarios](/testing/conformance) against a real
Grafana (`grafana/otel-lgtm` container, needs Docker).
