# Composite signals

Signals compose with arithmetic, a few functions and time shifts, over one or more metrics. Only operations that
PromQL and Datadog both support with the same meaning are offered, so a composite alert evaluates the same on every
backend. Alert on a composite with `Alert.Expr`.

## Metrics used on this page

```scala mdoc:silent
import oac4s.{Buckets, CounterDef, HistogramDef, LabelCodec, LabelKey, ValueKind}
import oac4s.alerts.*
import oac4s.alerts.datadog.DatadogQuery
import oac4s.filter.*
import oac4s.promql.PromQLSignal
import scala.concurrent.duration.*

enum Region derives LabelCodec:
  case Eu, Us

enum Method derives LabelCodec:
  case Get, Post

val RegionKey = LabelKey[Region]("region")

object Requests extends CounterDef[Long]("api.requests", ValueKind.LongKind):
  val region = label(RegionKey)
  val method = label[Method]("method")

object Errors extends CounterDef[Long]("api.errors", ValueKind.LongKind):
  val region = label(RegionKey)

object Payload
    extends HistogramDef[Double]("api.payload", Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("By"))(1000.0, 10000.0)):
  val region = label(RegionKey)

val requests = Signal.count(Requests)(Filter.All())
val errors   = Signal.count(Errors)(Filter.All())

def promql(s: Signal): String                  = PromQLSignal.signal(s, 1.hour)
def datadog(s: Signal): Either[String, String] = DatadogQuery.signal(s, 1.hour)
```

`Requests`, `Errors` and `Payload` each declare `label(RegionKey)`, so they share the `region` dimension (see
[Contextual labels](/metrics/contextual-labels)).

## Arithmetic

`+`, `-`, `*` and `/` combine two signals, or a signal and a number on the right:

```scala mdoc
promql(errors / requests)
datadog(errors / requests)
promql(Signal.ratio(Requests)(Filter.All(), Requests.method === Method.Post) * 100)
```

Numbers go on the right; for a constant on the left, use `Signal.const`:

```scala mdoc:fail
100 * errors
```

```scala mdoc
promql(Signal.const(1) - errors / requests)
```

## Functions

| oac4s           | PromQL         | Datadog        |
|-----------------|----------------|----------------|
| `.abs`          | `abs`          | `abs`          |
| `.log2`         | `log2`         | `log2`         |
| `.log10`        | `log10`        | `log10`        |
| `.clampMin(k)`  | `clamp_min`    | `clamp_min`    |
| `.clampMax(k)`  | `clamp_max`    | `clamp_max`    |
| `.orZero`       | `or vector(0)`, or the expected groups `* 0` | `default_zero` |
| `.shifted(d)`   | `offset d`     | `timeshift(q, -seconds)` |
| `Signal.perSecond` / `perMinute` / `perHour` / `per(c, unit)` | `rate(...) * k` | `count / (window / unit)` |
| `Signal.sum(histogram)` | `_sum` | `sum:h{}.as_count()` |

```scala mdoc
promql((errors - errors.shifted(1.day)).abs.clampMax(1000))
datadog((errors - errors.shifted(1.day)).abs.clampMax(1000))
```

### orZero

Inside a composite, leaves don't get the implicit zero of a standalone count: a leaf whose series don't exist has no
value, and so has the expression. `orZero` defaults a part to zero instead.

```scala mdoc
promql(errors.orZero / requests)
datadog(errors.orZero / requests)
```

Grouped, `orZero` spells out the expected groups, so it needs closed `groupBy` labels.

### shifted

`shifted(d)` evaluates a signal as it was `d` ago: the same window, a day or a week earlier. Shifts add up, and must
be positive whole seconds.

```scala mdoc
promql(errors.shifted(1.hour).shifted(1.day))
datadog(errors / errors.shifted(7.days))
```

### Rates and sums

```scala mdoc
promql(Signal.perMinute(errors))
datadog(Signal.perMinute(errors))
promql(Signal.sum(Payload)(Filter.All()) / requests)
datadog(Signal.sum(Payload)(Filter.All()) / requests)
```

## Alert.Expr

```scala mdoc:silent
val errorRateVsLastWeek = Alert.Expr.unsafeFrom(
  id          = "error-rate-vs-last-week",
  description = "Error rate doubled compared to a week ago",
  signal      = (errors.orZero / requests) / (errors.orZero / requests).shifted(7.days),
  window      = 1.hour,
  critical    = 2,
  groupBy     = List(RegionKey)
)
```

`Alert.Expr` takes the same parameters as the other cases (see [Defining alerts](/alerts/defining-alerts#parameters)),
with `Double` thresholds in the expression's own scale, no `minEvents`, `Resolve` as the default `onMissingData`, and
`groupBy: List[Signal.GroupBy]` where `Signal.GroupBy = Label[?, ?] | LabelKey[?]`.

## Grouping across metrics

A `Label` belongs to one metric, so it can only group an expression whose leaves are all on that metric. Across
metrics, group by a shared `LabelKey` every metric declares:

```scala mdoc
oac4s.alerts.grafana.PromQLSignal.query(errorRateVsLastWeek)
```

```scala mdoc
Alert.Expr.from("x", "x", errors / requests, 1.hour, critical = 0.1, groupBy = List(Requests.region))
Alert.Expr.from("x", "x", requests - requests.shifted(1.day), 1.hour, critical = 100, groupBy = List(Requests.method)).map(_.groupKeys)
```

`Requests.region` is declared from `RegionKey`, but it is still a label of `Requests` alone. The second one is fine: all its leaves are on `Requests`. Binary operators are matched on the group labels
(`on(region)` in PromQL; Datadog matches queries by their `by` tags).

## Semantics

- Every leaf is computed per group (summed by the grouping labels), without the implicit zero of a standalone count.
- An operator has a value only where both sides have one (PromQL's binary operator matching).
- Division by zero and non-finite results (e.g. `log10` of 0) have no value.
- A group has data when every leaf not under `orZero` has base data in its own (shifted) window: a base event for
  counters and histograms, a value for gauges and up-down counters. `signal.bases` lists them:

```scala mdoc
(errors.orZero / requests.shifted(1.day)).bases.map(b => b.metric.name -> b.shift)
```

Datadog monitors have a single time aggregation, so a composite can't mix quantiles, max, level statistics and
counts there; the [Datadog renderer](/backends/datadog-monitors#what-datadog-rejects) returns a `Left`:

```scala mdoc
datadog(Signal.count(Payload)(Filter.All()) + Signal.max(Payload)(Filter.All()))
```

## Validation

`Alert.Expr.from` rejects:

```scala mdoc
Alert.Expr.from("single", "x", errors, 1.hour, critical = 1)
Alert.Expr.from("const", "x", Signal.const(1) + 2, 1.hour, critical = 1)
Alert.Expr.from("shift", "x", errors - errors.shifted(1500.millis), 1.hour, critical = 1)
Alert.Expr.from("per", "x", Signal.per(errors, 0.seconds), 1.hour, critical = 1)
Alert.Expr.from("clamp", "x", errors.clampMax(Double.NaN), 1.hour, critical = 1)
Alert.Expr.from("quantile", "x", Signal.quantile(Payload)(1.5, Filter.All()) * 2, 1.hour, critical = 1)
```

- A single signal of another case (`count`, `ratio`, `fractionAbove`, `quantile`, `mean`, `max`, level signals) must
  use its dedicated alert case. `Signal.sum` alone is accepted.
- An expression of constants only has no metric.
- Shifts must be positive whole seconds, `per` units whole seconds, constants and clamp bounds finite.
- Leaves are validated like in the other cases (quantile range, `fractionAbove` bounds).
- `orZero` needs closed `groupBy` labels, as `ShowNoData` and `NotifyNoData` do.

## Dashboards

The same composites plot on dashboards with `Series.expr(signal)(by*)`, which takes labels of the signal's metric or
shared label keys:

```scala mdoc:compile-only
import oac4s.dashboards.*
Series.expr(Signal.sum(Payload)(Filter.All()) / requests)(RegionKey)   // bytes per request, per region
```

See [Dashboards](/dashboards/dashboards).

## Not offered

Left out on purpose, because PromQL and Datadog disagree on them (or one lacks them), so the same alert would mean
different things per backend:

- re-aggregation across groups (`avg by`, `min by`, `max by` over already grouped values),
- top-k and bottom-k,
- set operators (`and`, `or`, `unless`) and comparison operators between signals,
- smoothing (moving averages, EWMA),
- forecasts and anomaly detection.

Datadog's `anomalies()` and `forecast()` monitors are candidates for a Datadog-specific extension later.
