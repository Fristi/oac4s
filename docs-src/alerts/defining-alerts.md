# Defining alerts

An alert is a plain Scala value: a [signal](/alerts/signals) measured over a window, thresholds to compare it with,
and a few options. Alerts are built on the same metric definitions your application records with, so a label that
doesn't exist or a value outside its closed set doesn't compile.

```scala
libraryDependencies += "oac4s" %% "alerts" % "@VERSION@"
```

`alerts` depends on `filter` (label matchers) and `signal` (what is measured). Rendering to a backend is a separate
module: see [Grafana alert rules](/backends/grafana-alerts) and [Datadog monitors](/backends/datadog-monitors).

## Metrics used on this page

```scala mdoc:silent
import oac4s.{Buckets, CounterDef, GaugeDef, HistogramDef, LabelCodec, StringValued, ValueKind}
import oac4s.alerts.*
import oac4s.filter.*
import oac4s.squants.SquantsKinds
import _root_.squants.time.{Milliseconds, Seconds, Time}
import scala.concurrent.duration.*

enum Handler derives LabelCodec:
  case InvoiceEventHandler, RefundEventHandler

enum Outcome(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok     extends Outcome("ok")
  case Failed extends Outcome("failed")

enum ErrorClass derives LabelCodec:
  case Conversion, Timeout

object WebhookResult extends CounterDef[Long]("billing.webhook_result", ValueKind.LongKind):
  val handler    = label[Handler]("handler")
  val outcome    = label[Outcome]("outcome")
  val errorClass = label[ErrorClass]("error_class")

object WebhookDuration
    extends HistogramDef[Time](
      "billing.webhook_duration",
      Buckets.unsafeFrom(SquantsKinds.double(Seconds, "s"))(Milliseconds(100), Milliseconds(300), Seconds(1), Seconds(5))
    ):
  val handler = label[Handler]("handler")

object QueueDepth extends GaugeDef[Long]("billing.queue_depth", ValueKind.LongKind):
  val handler = label[Handler]("handler")
```

## Alert kinds

`Alert` is a sealed trait with one case per kind of signal. Each case fixes the threshold type and only has the
options that make sense for it.

| Case            | Signal                                                        | Thresholds                 | `minEvents` | Default `onMissingData` |
|-----------------|---------------------------------------------------------------|----------------------------|-------------|-------------------------|
| `Alert.Count`   | `Signal.count`                                                | `Double` (raw count)       | no          | `Default`               |
| `Alert.Ratio`   | `Signal.ratio`, `Signal.fractionAbove` (a `Signal.Fraction`)  | `Percent`                  | yes         | `Resolve`               |
| `Alert.Measure` | `Signal.quantile`, `Signal.mean`, `Signal.max` (a `Signal.Measure[A]`) | `A`, the histogram's type | yes   | `Resolve`               |
| `Alert.Level`   | `Signal.last`, `avgOverTime`, `maxOverTime`, `minOverTime` (a `Signal.Level[A]`) | `A`, the metric's type | no | `Resolve`          |
| `Alert.Expr`    | any composite signal, or `Signal.sum`                         | `Double`                   | no          | `Resolve`               |

The constructors are private. Every case is built through a validating factory on its companion: `from` returns
`Either[String, Alert.X]`, `unsafeFrom` takes the same parameters and throws `IllegalArgumentException`. Since the
case classes also hide `copy`, every `Alert` value you hold is valid.

### Count

Fires when the number of matching events (counter increments, or histogram observations) in the window crosses the
threshold. A window without events counts as zero under `OnMissingData.Default`, the default for counts.

```scala mdoc:silent
val conversionErrors = Alert.Count.unsafeFrom(
  id          = "invoice-webhook-conversion-errors",
  description = "Invoice webhook conversion errors",
  signal      = Signal.count(WebhookResult)(
                  WebhookResult.handler === Handler.InvoiceEventHandler &&
                    WebhookResult.errorClass === ErrorClass.Conversion),
  window      = 15.minutes,
  critical    = 5
)

val noTraffic = Alert.Count.unsafeFrom(
  id          = "no-webhooks",
  description = "No webhooks handled",
  signal      = Signal.count(WebhookDuration)(Filter.All()),  // a histogram's observations are events too
  window      = 10.minutes,
  critical    = 1,
  comparator  = Comparator.Below,
  pendingFor  = Some(5.minutes)
)
```

### Ratio

Fires when a fraction crosses a `Percent` threshold: `Signal.ratio` (the share of `base` events that also match
`subset`) or `Signal.fractionAbove` (the share of histogram observations above a bucket bound). `minEvents` skips
evaluation while the window has fewer `base` events than that, so a single failure at night doesn't page anyone.

```scala mdoc:silent
val failureRate = Alert.Ratio.unsafeFrom(
  id          = "invoice-webhook-failure-rate",
  description = "Invoice webhook failure rate",
  signal      = Signal.ratio(WebhookResult)(
                  base   = WebhookResult.handler === Handler.InvoiceEventHandler,
                  subset = WebhookResult.outcome === Outcome.Failed),
  window      = 15.minutes,
  warning     = Some(Percent(2)),
  critical    = Percent(5),
  minEvents   = Some(20)
)

val slowRequests = Alert.Ratio.unsafeFrom(
  id          = "webhook-slow",
  description = "Webhooks slower than 300ms",
  signal      = Signal.fractionAbove(WebhookDuration)(Milliseconds(300), Filter.All()),
  window      = 5.minutes,
  critical    = Percent(10)
)
```

### Measure

Fires when a statistic of a histogram's observations (quantile, mean or max) crosses the threshold. Thresholds are
in the histogram's own type and converted like recorded values, so `Milliseconds(250)` works on a histogram recorded
in seconds. A window without observations has no value and never fires; `minEvents` raises that cutoff, since a
quantile of three observations is noise.

```scala mdoc:silent
val p99 = Alert.Measure.unsafeFrom(
  id          = "webhook-p99",
  description = "Webhook p99 latency",
  signal      = Signal.quantile(WebhookDuration)(0.99, WebhookDuration.handler === Handler.InvoiceEventHandler),
  window      = 5.minutes,
  warning     = Some(Milliseconds(500)),
  critical    = Seconds(2),
  minEvents   = Some(10)
)

val meanLatency = Alert.Measure.unsafeFrom(
  id          = "webhook-mean",
  description = "Webhook mean latency",
  signal      = Signal.mean(WebhookDuration)(Filter.All()),
  window      = 5.minutes,
  critical    = Seconds(1)
)
```

On `Signal.max`, thresholds must be bucket bounds of the histogram and the comparator must be `Above`, see
[Signal.max](/alerts/grouping-missing-data#signal-max).

### Level

Fires when a statistic of a gauge's or up-down counter's value within the window crosses the threshold. Thresholds
are in the metric's own type. A level alert resolves as soon as the value drops, and a series that has a value never
goes missing again (the SDK keeps exporting it).

```scala mdoc:silent
val deepQueue = Alert.Level.unsafeFrom(
  id          = "queue-depth",
  description = "Webhook queue depth per handler",
  signal      = Signal.last(QueueDepth)(Filter.All()),
  window      = 5.minutes,
  warning     = Some(50L),
  critical    = 200L,
  groupBy     = List(QueueDepth.handler)
)
```

### Expr

Fires when a composite signal (arithmetic, functions and time shifts over one or more metrics) crosses the
threshold. Thresholds are plain `Double`s in the expression's own scale. `Signal.sum` alone also goes here. See
[Composite signals](/alerts/composite-signals).

```scala mdoc:silent
val failures = Signal.count(WebhookResult)(WebhookResult.outcome === Outcome.Failed)

val weekOverWeek = Alert.Expr.unsafeFrom(
  id          = "failures-week-over-week",
  description = "Failures doubled compared to a week ago",
  signal      = failures / failures.shifted(7.days),
  window      = 1.hour,
  critical    = 2
)
```

## Parameters

All factories take named parameters with the same names. Only `id`, `description`, `signal`, `window` and
`critical` are required.

| Parameter       | Type                                   | Default          | Meaning |
|-----------------|----------------------------------------|------------------|---------|
| `id`            | `String`                               | required         | Stable identifier. Must not be empty. Backends derive rule UIDs, titles and the `alert_id` label/tag from it. |
| `description`   | `String`                               | required         | Human summary (Grafana `summary` annotation, Datadog monitor name and default message). |
| `signal`        | depends on the case                    | required         | What is measured, see the table above. |
| `window`        | `FiniteDuration`                       | required         | The evaluation window. At least 1ms (Datadog needs whole minutes). |
| `critical`      | `Double`, `Percent` or `A`             | required         | The critical threshold. |
| `warning`       | `Option[...]` of the same type         | `None`           | Optional warning threshold. |
| `comparator`    | `Comparator`                           | `Above`          | `Above` fires when the value is greater than the threshold, `Below` when it is less. |
| `pendingFor`    | `Option[FiniteDuration]`               | `None`           | How long the condition must hold before firing (Grafana `for`). Must not be negative. |
| `minEvents`     | `Option[Long]`                         | `None`           | `Ratio` and `Measure` only. Fewer base events in the window means no data. Must be positive. |
| `labels`        | `Map[String, String]`                  | `Map.empty`      | Extra labels (Grafana) or tags (Datadog), e.g. `team`. |
| `groupBy`       | `List[Label[?, ?]]` (`Expr`: `List[Signal.GroupBy]`) | `Nil` | Evaluate per combination of the labels' values, see [Grouping](/alerts/grouping-missing-data). |
| `onMissingData` | `OnMissingData`                        | `Default` for `Count`, `Resolve` otherwise | What a group without data does, see [Missing data](/alerts/grouping-missing-data#missing-data). |

Every alert exposes the same accessors, whatever its case:

```scala mdoc
failureRate.thresholds
failureRate.minEvents
deepQueue.groupKeys
deepQueue.expectedGroups
p99.thresholds
```

`thresholds` lists `(Severity, Double)` pairs, warning first, in the signal's own scale: ratios as fractions in
`[0, 1]`, measures and levels converted to the recorded unit (here seconds). `Severity` is `Warning` or `Critical`.

## Percent

Ratio thresholds are `Percent`s: whole percentages in `[0, 100]`, so `0.05` and `5` can't be mixed up. `Percent(n)`
is checked at compile time and only takes literals:

```scala mdoc
Percent(5).value
Percent(5).fraction
```

```scala mdoc:fail
Percent(101)
```

For runtime values, `Percent.from` returns an `Either`. `Percent.Min` and `Percent.Max` are 0 and 100, and an
`Ordering[Percent]` is provided.

```scala mdoc
Percent.from(42).map(_.fraction)
Percent.from(120)
```

A raw `Double` is not a valid ratio threshold, and a `Percent` is not a valid count threshold:

```scala mdoc:fail
Alert.Ratio.unsafeFrom("x", "x", Signal.ratio(WebhookResult)(Filter.All(), Filter.All()), 5.minutes, critical = 0.05)
```

## Filters

Filters select the series a signal measures. They come from `oac4s.filter` and are tied to one metric: the type
parameter of `Filter[M]` is the singleton type of the metric whose labels it uses.

| Syntax                         | Meaning                          | PromQL                 | Datadog          |
|--------------------------------|----------------------------------|------------------------|------------------|
| `Filter.All()`                 | every series                     | no matchers            | `{*}`            |
| `label === value`              | label equals value               | `k="v"`                | `k:v`            |
| `label =!= value`              | label differs from value         | `k!="v"`               | `!k:v`           |
| `label.in(v1, v2)`             | label is one of the values       | `k=~"v1\|v2"`          | `k IN (v1,v2)`   |
| `f1 && f2`                     | both (filters are conjunctions)  | `k1="a",k2="b"`        | `k1:a AND k2:b`  |

`Filter.All() && f` is just `f`. There is no `||`: every filter is a conjunction of atomic matchers, which every
backend can express the same way.

```scala mdoc:silent
val invoiceFailures: Filter[WebhookResult.type] =
  WebhookResult.handler.in(Handler.InvoiceEventHandler, Handler.RefundEventHandler) &&
    WebhookResult.outcome =!= Outcome.Ok
```

```scala mdoc
invoiceFailures.atoms
```

Values come from the label's closed value set, so raw strings don't compile:

```scala mdoc:fail
WebhookResult.outcome === "failed"
```

And a label of one metric can't filter another:

```scala mdoc:fail
Signal.count(WebhookResult)(WebhookDuration.handler === Handler.InvoiceEventHandler)
```

Open labels (`label[String]`) accept any string value; see [Counters](/metrics/counters).

## Validation: `from` and `unsafeFrom`

Use `unsafeFrom` for static definitions (like all the alerts above): a mistake fails at startup or in the first test.
Use `from` when the parameters are only known at runtime, e.g. read from configuration:

```scala mdoc
Alert.Count.from(
  id          = "",
  description = "broken",
  signal      = Signal.count(WebhookResult)(Filter.All()),
  window      = Duration.Zero,
  critical    = Double.NaN,
  pendingFor  = Some((-1).second)
)
```

All problems are reported at once, as `alert '<id>': ` followed by the messages joined with `; `. The checks are:

| Check                                   | Applies to                        | Message |
|-----------------------------------------|-----------------------------------|---------|
| empty id                                | all                               | `id must not be empty` |
| window below 1ms                        | all                               | `window must be at least 1ms, got ...` |
| negative `pendingFor`                   | all                               | `pendingFor must not be negative, got ...` |
| `NaN` or infinite threshold             | `Count`, `Measure`, `Level`, `Expr` | `thresholds must be finite, got ...` |
| `minEvents` of 0 or less                | `Ratio`, `Measure`                | `minEvents must be positive, got ...` |
| quantile outside `(0, 1)`               | `Measure`                         | `quantile must be in (0, 1), got ...` |
| `fractionAbove` bound not a bucket bound | `Ratio`                          | `bound ... is not a bucket boundary of ...` |
| max with `Below`, or threshold not a bucket bound | `Measure` on `Signal.max` | `max alerts only support Comparator.Above`, `max threshold ... is not a bucket boundary of ...` |
| `groupBy` label of another metric, listed twice, more than 1000 groups, open label with a no-data mode | all | see [Grouping](/alerts/grouping-missing-data) |
| invalid composite parts, single signal, no metric | `Expr`                  | see [Composite signals](/alerts/composite-signals#validation) |

200ms is not one of `WebhookDuration`'s bucket bounds (100ms, 300ms, 1s, 5s), so this one has two problems:

```scala mdoc
Alert.Ratio.from(
  id          = "slow",
  description = "Slower than 200ms",
  signal      = Signal.fractionAbove(WebhookDuration)(Milliseconds(200), Filter.All()),
  window      = 5.minutes,
  critical    = Percent(5),
  minEvents   = Some(0)
)
```

`unsafeFrom` throws the same message:

```scala mdoc:crash
Alert.Measure.unsafeFrom(
  id          = "p100",
  description = "p100",
  signal      = Signal.quantile(WebhookDuration)(1.0, Filter.All()),
  window      = 5.minutes,
  critical    = Seconds(1)
)
```

Some mistakes are type errors rather than validation errors: a signal of the wrong kind for the alert case, or
`minEvents` on an alert that doesn't have it.

```scala mdoc:fail
Alert.Count.unsafeFrom("x", "x", Signal.count(WebhookResult)(Filter.All()), 5.minutes, critical = 1, minEvents = Some(5))
```

```scala mdoc:fail
Alert.Ratio.unsafeFrom("x", "x", Signal.count(WebhookResult)(Filter.All()), 5.minutes, critical = Percent(5))
```

Backends may reject alerts that are valid in the model but that they can't express, e.g. Datadog needs whole-minute
windows and the warning threshold on the right side of the critical one. Those are reported by the renderer, see
[Datadog monitors](/backends/datadog-monitors#what-datadog-rejects).

## Real-world example

The [example project](/example/walkthrough) defines its alerts in
`example/monitoring/src/main/scala/oac4s/example/monitoring/ExampleAlerts.scala`, over metrics with squants types
(`Time`, `Power`, `Temperature`):

```scala
object ExampleAlerts:
  def p99Latency(route: Route): Alert.Measure =
    Alert.Measure.unsafeFrom(
      id = s"http-p99-${route.toString.toLowerCase}",
      description = s"${route.labelValue} p99 latency",
      signal = Signal.quantile(HttpRequestDuration)(0.99, HttpRequestDuration.route === route),
      window = 5.minutes,
      warning = Some(Milliseconds(250)),
      critical = Seconds(1),
      minEvents = Some(10)
    )

  val generatorPower: Alert.Measure =
    Alert.Measure.unsafeFrom(
      id = "generator-power-p95",
      description = "Generator p95 power output",
      signal = Signal.quantile(GeneratorPower)(0.95, Filter.All()),
      window = 5.minutes,
      warning = Some(Kilowatts(100)),
      critical = Kilowatts(110),
      minEvents = Some(10)
    )

  val slowestRequest: Alert.Measure =
    Alert.Measure.unsafeFrom(
      id = "http-max-latency",
      description = "Slowest request per route",
      signal = Signal.max(HttpRequestDuration)(Filter.All()),
      window = 30.minutes,
      warning = Some(Milliseconds(500)),
      critical = Seconds(1),
      groupBy = List(HttpRequestDuration.route),
      onMissingData = OnMissingData.Resolve
    )

  val unprocessedMails: Alert.Level =
    Alert.Level.unsafeFrom(
      id = "mail-unprocessed",
      description = "Unprocessed mails per mailbox",
      signal = Signal.last(UnprocessedMails)(Filter.All()),
      window = 5.minutes,
      warning = Some(50L),
      critical = 200L,
      groupBy = List(UnprocessedMails.mailbox)
    )

  val generatorOverheating: Alert.Level =
    Alert.Level.unsafeFrom(
      id = "generator-overheating",
      description = "Generator peak temperature",
      signal = Signal.maxOverTime(GeneratorTemperature)(Filter.All()),
      window = 5.minutes,
      warning = Some(Celsius(80)),
      critical = Celsius(95),
      groupBy = List(GeneratorTemperature.generator)
    )

  val all: List[Alert] =
    Route.values.toList.map(p99Latency) ++ List(slowestRequest, generatorPower, generatorOverheating, unprocessedMails)
```

A few things worth noting:

- `p99Latency` is a function: one alert per route, with the route in the id. A plain function over closed enum values
  is often simpler than `groupBy` when each instance needs its own threshold.
- `generatorPower` thresholds are `Kilowatts`, `generatorOverheating` thresholds are `Celsius`: the compiler checks
  the unit's dimension, and the metric's kind converts to the recorded unit.
- `slowestRequest` uses `Signal.max`, so `Milliseconds(500)` and `Seconds(1)` are bucket bounds of
  `HttpRequestDuration`.

The values are ordinary Scala values, so you can inspect them:

```scala mdoc
oac4s.example.monitoring.ExampleAlerts.all.map(a => a.id -> a.thresholds)
```

Next: every [signal](/alerts/signals) you can alert on, and what it becomes in PromQL.
