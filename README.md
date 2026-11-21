# oac4s — Observability as Code for Scala

Define your metrics **and** the alerts on them once, as type-checked Scala values. Use the same definitions to
emit metrics from your app, render alert rules for your monitoring backend, and unit-test those alerts without
running any infrastructure.

## Why

Most setups keep metrics in application code and alerts in a separate repo, often in another language (YAML,
Terraform, CDK). Label names drift, typos in label values end up in alert rules that never fire, and nobody
tests alerts until there's an incident. oac4s keeps both in one place, and the compiler checks them:

- **One source of truth.** A `CounterDef` is a pure description. It is used to create the runtime instrument
  and to declare alerts.
- **Bounded cardinality by default.** Label values come from closed enums (`derives LabelCodec`), and `maxSeries`
  gives an upper bound on the number of series. `label[String]` opts into an open label for values only known at
  runtime (JVM pool or GC names); `maxSeries` is then `None`.
- **Labels are scoped to their metric.** A label from one metric can't be used to record or filter another
  metric. That mistake fails to compile.
- **Backend-neutral.** Both metrics and alerts are abstract models, with pluggable backends and renderers.
- **Testable alerts.** An in-memory runtime with a manual clock lets you assert which alerts fire, at what
  severity and when.

## Example

```scala
import oac4s.*
import oac4s.alerts.*
import oac4s.filter.*
import scala.concurrent.duration.*

enum Handler derives LabelCodec:
  case InvoiceEventHandler, RefundEventHandler

enum Outcome(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok     extends Outcome("ok")
  case Failed extends Outcome("failed")

object WebhookHandlerResult
    extends CounterDef[Long]("billing_service.webhook_handler_result", ValueKind.LongKind):
  val handler = label[Handler]("handler")
  val outcome = label[Outcome]("outcome")

// Emit (any CounterAlgebra backend)
for
  ctr <- alg.unsafeCounter(WebhookHandlerResult) // or alg.counter(...): Either[String, F[...]], Left on duplicate label keys
  _   <- alg.inc(ctr, WebhookHandlerResult.handler := Handler.InvoiceEventHandler, WebhookHandlerResult.outcome := Outcome.Ok)
yield ()

// Alert on the same definition
val failureRate = Alert.Ratio.unsafeFrom( // or Alert.Ratio.from(...): Either[String, Alert.Ratio]
  id          = "invoice-webhook-failure-rate",
  description = "Invoice webhook failure rate",
  signal      = Signal.ratio(WebhookHandlerResult)(
                  base   = WebhookHandlerResult.handler === Handler.InvoiceEventHandler,
                  subset = WebhookHandlerResult.outcome === Outcome.Failed),
  window      = 15.minutes,
  warning     = Some(Percent(2)),   // ratio thresholds are compile-time checked Percents
  critical    = Percent(5),
  minEvents   = Some(20)            // ignore low-traffic windows
)
```

An `Alert` is an `Alert.Count` (raw-count thresholds), an `Alert.Ratio` (`Percent` thresholds, plus an optional
`minEvents` cutoff) or an `Alert.Measure` (a histogram quantile or mean, thresholds in the metric's own type). All
support `===` / `=!=` / `in` / `&&` filters, warning and critical thresholds, `Above` / `Below` comparators and
`pendingFor`. Alerts are only built through validating factories: `from` returns an `Either`, and `unsafeFrom`
throws for statically known definitions.

## Histograms

A `HistogramDef` has the same closed, metric-scoped labels as a `CounterDef`, plus explicit bucket boundaries given
in the metric's own type and validated by `Buckets.from` (or `Buckets.unsafeFrom` for static definitions). Record with any `HistogramAlgebra[F]` (`Otel4sHistogramAlgebra`, `TestHistogramAlgebra`,
`withScope` for contextual labels):

```scala
object WebhookDuration
    extends HistogramDef[Time](
      "billing_service.webhook_duration",
      Buckets.unsafeFrom(SquantsKinds.double(Seconds, "s"))(Milliseconds(100), Milliseconds(300), Seconds(1), Seconds(5))
    ):
  val handler = label[Handler]("handler")

for
  h <- hal.unsafeHistogram(WebhookDuration)
  _ <- hal.record(h, Milliseconds(420), WebhookDuration.handler := Handler.InvoiceEventHandler)
yield ()
```

Alerts on histograms:

| Signal                                  | Alert            | Example                          |
|-----------------------------------------|------------------|----------------------------------|
| `Signal.quantile(h)(0.99, filter)`      | `Alert.Measure`  | p99 latency above `Seconds(2)`   |
| `Signal.mean(h)(filter)`                | `Alert.Measure`  | mean payload above 1 MB          |
| `Signal.fractionAbove(h)(bound, filter)`| `Alert.Ratio`    | more than 1% slower than 300ms   |
| `Signal.count(h)(filter)`               | `Alert.Count`    | traffic dropped (`Below`)        |
| `Signal.ratio(h)(base, subset)`         | `Alert.Ratio`    | share of observations for a label|

Quantiles are interpolated within buckets (as Prometheus' `histogram_quantile` does), so their accuracy depends on the
boundaries. `fractionAbove` is exact, and its bound must be one of the boundaries, which makes it the better fit for
SLO-style alerts. Measures and fractions have no value without observations in the window, so they never fire on
idle traffic; `minEvents` raises that cutoff.

## Gauges and up-down counters

A `GaugeDef` holds the last recorded value of each label set (a temperature, a queue length sampled from elsewhere).
An `UpDownCounterDef` holds the sum of everything added, positive or negative (open connections, queued items). Both
have the same labels as a `CounterDef`. Record them with a `GaugeAlgebra[F]` (`record`) or an
`UpDownCounterAlgebra[F]` (`add`, `inc`, `dec`): `Otel4sGaugeAlgebra`, `Otel4sUpDownCounterAlgebra`, the
`TestGaugeAlgebra` / `TestUpDownCounterAlgebra` in the testkit, or `withScope` for contextual labels.

```scala
object ActiveRequests extends UpDownCounterDef[Long]("http.server.active_requests", ValueKind.LongKind):
  val route = label[Route]("route")

for
  c <- udc.unsafeUpDownCounter(ActiveRequests)
  _ <- udc.inc(c, ActiveRequests.route := Route.Home)
  _ <- udc.dec(c, ActiveRequests.route := Route.Home)
yield ()
```

They have values, not events, so `Signal.count` and `Signal.ratio` don't accept them. Query their value within the
window instead, and alert with `Alert.Level`:

| Signal                       | Value                                            | PromQL                             |
|------------------------------|--------------------------------------------------|------------------------------------|
| `Signal.last(m)(filter)`     | sum over the series of each one's latest value   | `sum(last_over_time(...))`         |
| `Signal.avgOverTime(m)(filter)` | sum over the series of each one's average     | `sum(avg_over_time(...))`          |
| `Signal.maxOverTime(m)(filter)` | largest value of any series                   | `max(max_over_time(...))`          |
| `Signal.minOverTime(m)(filter)` | smallest value of any series                  | `min(min_over_time(...))`          |

Each pairs the per-series statistic with the one cross-series aggregation Datadog agrees on, so group by a label
where the total isn't what you want. A level alert resolves as soon as the value drops, not once the window passes,
and a series that has a value never goes missing again (the SDK keeps exporting it).

## Modules

All library modules live under `modules/`; a runnable end-to-end example is in [`example/`](example/README.md).

| Module              | Purpose                                                                       | Status   |
|---------------------|-------------------------------------------------------------------------------|----------|
| `core`              | `CounterDef`, `HistogramDef`, `GaugeDef`, `UpDownCounterDef`, closed-set, open (`String`) and shared (`LabelKey`) labels, and an algebra for each | ✅ |
| `context`           | Fills shared labels from the ambient scope (`LabelScope`, `withScope`)        | ✅       |
| `otel4s`            | Metrics backend on [otel4s](https://github.com/typelevel/otel4s) (OTLP): counters, histograms, gauges and up-down counters | ✅ |
| `squants`           | Typed metric values from [squants](https://github.com/typelevel/squants), any unit of measure | ✅ |
| `coulomb`           | Typed metric values from [coulomb](https://github.com/erikerlandson/coulomb), any unit, converted between compatible units | ✅ |
| `cats-effect`       | `LabelScope` on `IOLocal`                                                     | ✅       |
| `cats-mtl`          | `LabelScope` on a cats-mtl `Local` (tagless final, `Kleisli`, ...)            | ✅       |
| `alerts`            | Backend-neutral alert model and the `AlertRenderer[Out]` interface            | ✅       |
| `alerts-testkit`    | In-memory metrics plus alert evaluation with a manually advanced clock        | ✅       |
| `alerts-conformance` | Backend-neutral alert scenarios; the testkit is the reference, backends run the same suite | ✅ |
| `filter`            | Backend-neutral label filter AST (`===`, `=!=`, `in`, `&&`)                 | ✅       |
| `signal`            | What is measured over a window (`count`, `ratio`, `quantile`, ...); shared by alerts and dashboards | ✅ |
| `promql`            | Translates filters and signals to PromQL; Prometheus metric naming           | ✅       |
| `alerts-grafana`    | Grafana-managed alert rules via the Grafana Foundation SDK (Prometheus data sources) | ✅  |
| `alerts-datadog`    | Datadog monitors via the official `datadog-api-client` models                 | ✅       |
| `grafana`           | Grafana data sources and UIDs, shared by alert and dashboard renderers        | ✅       |
| `dashboards`        | Backend-neutral dashboards: variables on shared label keys, widgets over signals | ✅    |
| `dashboards-grafana`| Grafana dashboards via the Grafana Foundation SDK (Prometheus data sources)   | ✅       |
| `grafana-provisioner` | Plan/apply a committed lock dir of dashboards and rule groups to Grafana over its HTTP API | ✅ |
| `sbt-oac4s-semconv` | sbt plugin generating metric definitions from OpenTelemetry semantic convention YAML | ✅ |
| `blocks/jvm-metrics` | JVM runtime metric definitions, generated from the semconv JVM model          | ✅       |
| `blocks/jvm-alerts` | Configurable JVM alerts with sane defaults (heap after GC, GC overhead, CPU, ...) | ✅  |
| `blocks/jvm-dashboard` | Configurable JVM dashboard with sane defaults                             | ✅       |
| `prometheus`        | Native Prometheus client metrics backend                                      | planned  |
| `datadog4s`         | Metrics backend on datadog4s                                                  | planned  |
| `zio`               | `LabelScope` on `FiberRef`, metrics on zio-telemetry                          | planned  |

See [blocks/README.md](blocks/README.md) for the semconv plugin and the JVM blocks.

To add a metrics backend, implement `CounterAlgebra[F]`, `HistogramAlgebra[F]`, `GaugeAlgebra[F]` and
`UpDownCounterAlgebra[F]`. To add an alert or dashboard target, implement
`AlertRenderer[Out]` or `DashboardRenderer[Out]`.

## Contextual labels

Some dimensions depend on *where* in the application a metric is recorded, such as the tenant, region or entry
point. They are set once, higher up (e.g. in middleware), and inherited by everything running in that fiber. A
shared `LabelKey` defines such a dimension, and each metric that has it declares `label(key)`:

```scala
enum Tenant derives LabelCodec:
  case Acme, Globex

val TenantKey = LabelKey[Tenant]("tenant")

object Requests extends CounterDef[Long]("http.requests", ValueKind.LongKind):
  val route  = label[Route]("route")
  val tenant = label(TenantKey)        // an ordinary label: counts in maxSeries, usable in alert filters

import oac4s.context.*                 // `:=` on keys
import oac4s.catseffect.*              // or oac4s.catsmtl.* with LocalLabelScope.fromLocal[F]

for
  scope <- IOLocalLabelScope.create
  alg    = Otel4sCounterAlgebra[IO](meter).withScope(scope)
  c     <- alg.unsafeCounter(Requests)
  _     <- scope.scoped(TenantKey := Tenant.Acme)(
             alg.inc(c, Requests.route := Route.Home))   // recorded with route=Home, tenant=Acme
yield ()
```

Declaring the dimension is a definition concern (core); filling it from the fiber scope is a separate, opt-in
runtime concern (`context` + an effect module). `withScope` decorates any `CounterAlgebra`, so the otel4s backend and
the testkit both work with it. Only metrics that declared a key pick it up. If the key isn't in scope the label is
omitted, and a value passed explicitly wins over the scope. Child fibers inherit their parent's scope, and nothing a
child sets leaks back.

## Typed values

Backends only record `Long` and `Double`. To record a richer type, `contramap` a primitive kind onto it. You can
also attach the OpenTelemetry (UCUM) unit, which is then used for the exported instrument and the Prometheus metric
name unless the `CounterDef` sets `unit` explicitly:

```scala
final case class Bytes(n: Long)
val BytesKind: ValueKind[Bytes] = ValueKind.LongKind.contramap[Bytes](_.n).withUnit("By")

object ResponseSize extends CounterDef[Bytes]("http.response.size", BytesKind)   // http_response_size_bytes_total
alg.add(ctr, Bytes(512))
```

`add` accepts any value with an `Accepts[A, B]` instance and converts it to the counter's type `A` first. Core
covers `A` itself, its subtypes and `Int` literals; modules add more.

The `squants` and `coulomb` modules work for any unit through generic `long` / `double` kinds. You pick the unit to
record in and its UCUM name; values in any compatible unit are converted:

```scala
// squants: any unit of the dimension is accepted
import oac4s.squants.SquantsKinds
object Sent extends CounterDef[Information]("net.sent", SquantsKinds.long(Bytes, "By"))
alg.add(ctr, Kibibytes(2))                                // recorded as 2048 By

// coulomb: any convertible unit is accepted with the import, other dimensions don't compile
import oac4s.coulomb.CoulombKinds
import oac4s.coulomb.given
object Sent extends CounterDef[Quantity[Long, Byte]]("net.sent", CoulombKinds.long[Byte]("By"))
alg.add(ctr, 2048L.withUnit[Byte])
alg.add(ctr, 2L.withUnit[Kilo * Byte])                    // recorded as 2000 By
alg.add(ctr, 1L.withUnit[Second])                         // does not compile
```

`inc` needs a `Numeric[A]`, so for typed kinds use `add` with an explicit quantity.

## Grouping, max and missing data

```scala
Alert.Measure.unsafeFrom(
  id            = "http-max-latency",
  description   = "Slowest request per route",
  signal        = Signal.max(HttpRequestDuration)(Filter.All()),
  window        = 30.minutes,
  critical      = Seconds(1),                 // must be a bucket bound
  groupBy       = List(HttpRequestDuration.route),
  onMissingData = OnMissingData.NotifyNoData
)
```

- `groupBy` evaluates the alert per combination of the labels' values, one instance each (`by {route}` on Datadog,
  multi-dimensional rules on Grafana). Labels must belong to the signal's metric.
- `Signal.max` is the largest observation. Datadog distributions keep it exactly. Prometheus classic histograms
  don't, so a max alert takes bucket bounds as thresholds and `Comparator.Above`: "max > b" is then exactly "some
  observation is above b", which every backend evaluates the same way. As a value (dashboards) it is the upper
  bound of the highest bucket with observations.
- A group has no data when it has fewer than `max(1, minEvents)` base events in the window. `onMissingData`
  mirrors Datadog's `on_missing_data`: `Default` (counts are zero, other signals keep their last state; the default
  for counts), `Resolve` (the default otherwise), `ShowNoData` and `NotifyNoData`. Expected groups are the cross
  product of the labels' closed value sets, so a group that never reported counts as missing too. Grouped by an open
  (`String`) label, only observed groups exist: `ShowNoData`, `NotifyNoData` and `orZero` need closed labels.

## Composite signals

Signals compose with functions that PromQL and Datadog both support with the same meaning:

```scala
val RegionKey = LabelKey[Region]("region")   // declared by both metrics with `label(RegionKey)`
val errors    = Signal.count(Errors)(Filter.All())
val requests  = Signal.count(Requests)(Filter.All())

Alert.Expr.unsafeFrom(
  id       = "error-rate-vs-last-week",
  description = "Error rate doubled compared to a week ago",
  signal   = (errors.orZero / requests) / (errors.orZero / requests).shifted(7.days),
  window   = 1.hour,
  critical = 2,
  groupBy  = List(RegionKey)                 // across metrics: a shared LabelKey
)
Series.expr(Signal.sum(Payload)(Filter.All()) / requests)(RegionKey)   // bytes per request, per region
```

| oac4s | PromQL | Datadog |
|---|---|---|
| `a + b`, `-`, `*`, `/` (signals or numbers) | `a / on(keys) b` | `a / b` |
| `.abs`, `.log2`, `.log10`, `.clampMin(k)`, `.clampMax(k)` | `abs`, `log2`, `log10`, `clamp_min`, `clamp_max` | same names |
| `.orZero` | `or vector(0)`, or the expected groups `* 0` | `default_zero` |
| `.shifted(7.days)` | `offset 7d` | `timeshift(q, -604800)` |
| `Signal.perSecond` / `perMinute` / `perHour` | `rate(...) * k` | `count / (window / unit)` |
| `Signal.sum(histogram)` | `_sum` | `sum:h{}.as_count()` |

Inside a composite, leaves are summed per group without the implicit zero of a standalone count. An operator has
a value only where both sides do, and a group has data when every leaf not under `orZero` has base events.
Datadog monitors have a single time aggregation, so a composite can't mix quantiles, max and counts there. Not
offered because the backends disagree: re-aggregation across groups (avg/min/max by), top-k, set and comparison
operators between signals, smoothing, forecasts and anomaly detection.

## Grafana alert rules

`alerts-grafana` builds Grafana-managed alert rules with the
[Grafana Foundation SDK](https://github.com/grafana/grafana-foundation-sdk). Each rule queries a typed data
source, and the data source's type fixes the query language. Only data sources with a `SignalQuery` compiler are
accepted, so an unsupported pairing fails to compile. Prometheus (PromQL) is supported today. SQL sources such as
Postgres and MySQL can be added later as new `GrafanaDatasource` cases.

```scala
import oac4s.alerts.grafana.*

val renderer = GrafanaAlertRenderer.unsafeFrom(GrafanaDatasource.Prometheus(uid = "prom"), folderUid = "billing")
renderer.render("billing", List(failureRate))       // SDK RuleGroup
renderer.renderJson("billing", List(failureRate))   // body for PUT /api/v1/provisioning/folder/{uid}/rule-groups/{group}
```

Each threshold becomes one rule, labelled `severity` and `alert_id`. Query `A` is the signal in PromQL. A
`minEvents` cutoff makes it return no data, and no data counts as OK. Query `B` is a Grafana threshold expression
on `A`. Metric names follow Prometheus' OTLP translation (for example `..._total` and unit suffixes), so queries
match metrics exported through otel4s.

Filters are a backend-neutral AST in `oac4s.filter`. `oac4s.promql` translates them to PromQL label matchers.

Histogram signals become `histogram_quantile(...)` over `_bucket`, `1 - bucket{le=...} / _count`, `_sum / _count`
and `_count`, gated so windows without observations return no data.

Grouped alerts use `sum by (...)` and gate each group on having data. Missing groups follow `onMissingData`:
`Resolve` resolves them on the next evaluation, `Default` zero-fills counts for every expected group and otherwise
keeps the last state (`KeepLast`), and `ShowNoData` / `NotifyNoData` add a companion rule `<id> no data` that fires
once per group without data (labelled `oac4s_state=nodata`). Grafana can't show a state without notifying, so
`ShowNoData` only adds `oac4s_notify=false` for notification policies to route on.

## Datadog monitors

`alerts-datadog` builds monitors with the official
[datadog-api-client](https://github.com/DataDog/datadog-api-client-java) models, for metrics sent to Datadog over
OTLP (names kept, attributes as tags, histograms as distributions):

```scala
import oac4s.alerts.datadog.*

val renderer = DatadogMonitorRenderer(tags = List("service:billing"))
renderer.render("billing", List(failureRate, p99))   // Either[List[String], List[DatadogAlert]]
DatadogMonitorRenderer.toJson(monitor)              // body for POST /api/v1/monitor
```

Each alert is one `query alert` monitor with both thresholds:

| Signal          | Datadog query                                                        |
|-----------------|----------------------------------------------------------------------|
| `count`         | `sum(last_15m):default_zero(sum:m{tags}.as_count())`                 |
| `ratio`         | `sum(last_15m):sum:m{base,subset}.as_count() / sum:m{base}.as_count()` |
| `quantile`      | `percentile(last_5m):p99:h{tags}` (p50, p75, p90, p95, p99 only)     |
| `fractionAbove` | `sum(last_5m):count(v: v>0.3):h{tags}.as_count() / count:h{tags}.as_count()` |
| `mean`          | `sum(last_5m):sum:h{tags}.as_count() / count:h{tags}.as_count()`     |
| `max`           | `max(last_30m):max:h{tags}`                                          |

`groupBy` adds ` by {k1,k2}` to every aggregation, and `onMissingData` sets the monitor's `on_missing_data`.
Counts only default to zero under `OnMissingData.Default`.

Datadog queries can't be gated on a second condition, so an alert with `minEvents` becomes a silent `signal` and
`gate` monitor plus a notifying composite. Composites refer to monitors by id, so create `signal` and `gate` first
and then `alert.composite(signalId, gateId)`. Alerts Datadog can't express (other quantiles, windows that aren't
whole minutes, a warning beyond the critical threshold) are returned as `Left`.

Datadog computes percentiles from DDSketch (about 1% relative error) instead of buckets, so values can differ
slightly from the testkit, which follows PromQL. `DatadogValidateSuite` checks every rendered monitor against
`POST /api/v1/monitor/validate` when `DD_API_KEY` and `DD_APP_KEY` are set. Worth adding later: `anomalies()` and
`forecast()` monitors, and SLO objects with burn-rate alerts.

## Dashboards

`dashboards` describes dashboards as pure data over the same metric definitions and `Signal`s as alerts.
`dashboards-grafana` interprets them with the Grafana Foundation SDK.

- **Variables** are built from shared `LabelKey`s, the same contextual dimensions `LabelScope` fills in (env,
  tenant, ...). Their options are the key's closed value set, so no `label_values` query is needed; an open key
  (`LabelKey[String]`) becomes a `label_values` query variable, narrowed by the variables before it. Every metric
  widget is filtered by every variable. `Dashboard.from` returns `Left` if a widget's metric has no label of that
  key, unless the widget lists it in `ignoreVariables`.
- **Series** are a signal over time: `Series.rate(m)(filter, by*)` for events per second, `Series.of(signal)(by*)`
  for anything else. Group-by labels must belong to the signal's metric (checked at compile time).
- **Widgets**: `TimeSeries`, `Stat`, `Widget.heatmap(h)` (bucket rates) and `Text`. `Widget.forAlert(alert)` plots
  an alert's signal over its window with its warning and critical lines.
- **Typed thresholds**: `Threshold.of(h)(Milliseconds(500))` converts with the metric's kind (squants, coulomb),
  `Threshold.percent(Percent(5))` is for ratios. A threshold in the wrong unit for its widget is a validation error.

```scala
import oac4s.dashboards.*
import oac4s.dashboards.grafana.*

val dashboard = Dashboard.unsafeFrom(            // or Dashboard.from(...): Either[String, Dashboard]
  uid       = "http",
  title     = "HTTP",
  variables = List(Variable(EnvKey, multi = false, defaults = List(Env.Prod)), Variable(TenantKey)),
  rows      = List(
    Row("Traffic", List(
      Widget.Stat("Requests/s", Series.rate(Requests)(Filter.All())),
      Widget.TimeSeries("By outcome", List(Series.rate(Requests)(Filter.All(), Requests.outcome))),
      Widget.forAlert(failureRate))),
    Row("Latency", List(
      Widget.TimeSeries("p99", List(Series.of(Signal.quantile(Latency)(0.99, Filter.All()))(Latency.route)),
                        thresholds = List(Threshold.of(Latency)(Milliseconds(500)))),
      Widget.heatmap(Latency)("Distribution")))
  )
)

val renderer = GrafanaDashboardRenderer(GrafanaDatasource.Prometheus(uid = "prom"))
renderer.render(dashboard)                         // SDK Dashboard
renderer.provisioningJson(dashboard)               // body for POST /api/dashboards/db
```

Queries use `$__rate_interval` and add one matcher per variable (`env=~"$env"`), so `All` and multiple values work.
Units come from the series: `ops` for rates, `percentunit` for ratios, and the metric's UCUM unit mapped to Grafana's
(`s`, `ms`, `bytes`, ...) for histogram statistics. Widgets are placed explicitly: each row starts on a new line,
and widgets flow left to right and wrap at 24 columns.

## Testing alerts

```scala
for
  rt  <- TestAlertRuntime.manual[IO](List(failureRate))
  alg  = TestCounterAlgebra[IO](rt.recorder)
  ctr <- alg.unsafeCounter(WebhookHandlerResult) // or alg.counter(...): Either[String, F[...]], Left on duplicate label keys
  _   <- alg.add(ctr, 30L, WebhookHandlerResult.handler := Handler.InvoiceEventHandler,
                         WebhookHandlerResult.outcome := Outcome.Failed)
  _   <- rt.advance(1.minute)
  f   <- rt.firing   // Set(("invoice-webhook-failure-rate", Critical), (..., Warning))
yield ...
```

The testkit evaluates exactly the PromQL that `alerts-grafana` queries, without Prometheus' `increase()`
extrapolation. It also exposes per-rule `states` (Inactive / Pending / Firing), a transition `history` and the
current signal `value`. Use `TestHistogramAlgebra` for histograms; quantiles follow `histogram_quantile`.

### Conformance

`alerts-conformance` holds a catalog of backend-neutral scenarios (`Catalog.all`): each one has alerts, a timeline of
emissions and time steps, and explicit expectations (`Expect`, `Hold`, `ExpectValue`, `ExpectValues`) on alert
instances (alert, severity, group, firing or no data) and signal values. A backend implements `AlertBackend` and
extends `AlertConformanceSuite`. The suite runs every scenario concurrently against it and reports one test each.
Features a backend knowingly diverges on go in `gaps` and show up as ignored tests with the reason.

- `TestkitConformanceSuite`: the testkit, the reference implementation.
- `GrafanaConformanceSuite` (`alerts-grafana`, needs Docker): one `grafana/otel-lgtm` container, a rule group and an
  OTLP-exporting SDK per scenario, metrics emitted through otel4s.
- `DatadogRenderConformanceSuite`: offline for now. Every catalog alert must render. A live backend comes later.

When every backend passes the same explicit expectations, the testkit is right and the contract holds. To add a
scenario, give its metrics the `conformance.<id>.` prefix, start every label set with a zero baseline (Prometheus'
`increase()` needs a previous sample), and keep values clear of thresholds (Prometheus extrapolates).

## Build

Scala 3.9, sbt 2.

```sh
sbt test
sbt "alertsGrafana/Test/runMain oac4s.alerts.grafana.printRules"   # print example rule group JSON
sbt grafanaGenerate                                               # render example alerts/dashboard into example/grafana/generated
sbt grafanaPlan / grafanaApply                                    # dry run / apply them to the example Grafana (example/README.md)
```
