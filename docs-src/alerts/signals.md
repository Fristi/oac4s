# Signals

A `Signal` is what an alert (or a dashboard widget) measures over a window: a count, a ratio, a quantile, a gauge's
latest value. Signals live in the `signal` module, shared by alerts and dashboards, and `oac4s.alerts` re-exports
`Signal` so one import is enough.

```scala
libraryDependencies += "oac4s" %% "signal" % "@VERSION@"   // already a dependency of alerts and dashboards
libraryDependencies += "oac4s" %% "promql" % "@VERSION@"   // PromQL translation, used below
```

Every factory ties its filters to the metric it is given, so a label of another metric doesn't compile. The PromQL
shown on this page is the real output of `oac4s.promql.PromQLSignal.signal(signal, window)`, the ungrouped form
shared by alert rules and dashboards. Alert rules add a gate on top (see
[Grafana alert rules](/backends/grafana-alerts#queries)).

## Metrics used on this page

```scala mdoc:silent
import oac4s.{Buckets, CounterDef, GaugeDef, HistogramDef, LabelCodec, StringValued, UpDownCounterDef, ValueKind}
import oac4s.alerts.*
import oac4s.filter.*
import oac4s.promql.PromQLSignal
import scala.concurrent.duration.*

enum Route derives LabelCodec:
  case Home, Checkout

enum Status(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok    extends Status("ok")
  case Error extends Status("error")

object Requests extends CounterDef[Long]("http.requests", ValueKind.LongKind):
  val route  = label[Route]("route")
  val status = label[Status]("status")

object Latency
    extends HistogramDef[Double]("http.latency", Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("s"))(0.1, 0.3, 1.0, 5.0)):
  val route = label[Route]("route")

object Temperature extends GaugeDef[Double]("room.temperature", ValueKind.DoubleKind.withUnit("Cel")):
  val route = label[Route]("route")

object InFlight extends UpDownCounterDef[Long]("http.in_flight", ValueKind.LongKind):
  val route = label[Route]("route")

def promql(s: Signal): String = PromQLSignal.signal(s, 5.minutes)
```

## Overview

| Constructor                                  | Metric                       | Value                                                | Alert            |
|----------------------------------------------|------------------------------|------------------------------------------------------|------------------|
| `Signal.count(m)(filter)`                    | counter, histogram           | number of events in the window                       | `Alert.Count`    |
| `Signal.ratio(m)(base, subset)`              | counter, histogram           | `count(base && subset) / count(base)`, in `[0, 1]`   | `Alert.Ratio`    |
| `Signal.fractionAbove(h)(bound, filter)`     | histogram                    | share of observations above `bound`, in `[0, 1]`     | `Alert.Ratio`    |
| `Signal.quantile(h)(q, filter)`              | histogram                    | the `q`-quantile, interpolated within buckets        | `Alert.Measure`  |
| `Signal.mean(h)(filter)`                     | histogram                    | sum / count of the observations                      | `Alert.Measure`  |
| `Signal.max(h)(filter)`                      | histogram                    | largest observation                                  | `Alert.Measure`  |
| `Signal.sum(h)(filter)`                      | histogram                    | sum of the observations (e.g. bytes)                 | `Alert.Expr`     |
| `Signal.last(m)(filter)`                     | gauge, up-down counter       | sum over series of each one's latest value           | `Alert.Level`    |
| `Signal.avgOverTime(m)(filter)`              | gauge, up-down counter       | sum over series of each one's average                | `Alert.Level`    |
| `Signal.maxOverTime(m)(filter)`              | gauge, up-down counter       | largest value of any series                          | `Alert.Level`    |
| `Signal.minOverTime(m)(filter)`              | gauge, up-down counter       | smallest value of any series                         | `Alert.Level`    |
| `Signal.perSecond(c)`, `perMinute`, `perHour`, `per(c, unit)` | a `Signal.count` | events per unit, averaged over the window   | `Alert.Expr`     |
| `Signal.const(k)`                            | none                         | a number, for composites                             | inside `Alert.Expr` |

Counters and histograms are *event* metrics (`EventDef`): an event is a counter increment or a histogram observation
(its `_count`). Gauges and up-down counters are *level* metrics (`LevelDef`): they have a value, not events. The
factories only accept the matching metric type, so `Signal.count` on a gauge doesn't compile:

```scala mdoc:fail
Signal.count(Temperature)(Filter.All())
```

## Counts and ratios

`Signal.count` is the number of matching events in the window. A standalone count has the implicit value zero when
nothing happened.

```scala mdoc
promql(Signal.count(Requests)(Requests.status === Status.Error))
promql(Signal.count(Latency)(Filter.All()))
```

`Signal.ratio` divides the events matching `base && subset` by those matching `base`. A window with `base` events
but no `subset` events is 0, not missing; a window without `base` events has no value.

```scala mdoc
promql(Signal.ratio(Requests)(base = Requests.route === Route.Checkout, subset = Requests.status === Status.Error))
```

## Histogram statistics

`Signal.quantile` follows Prometheus' `histogram_quantile`: it interpolates within buckets, so its accuracy depends on
the bucket boundaries. `q` must be in `(0, 1)`, checked by the alert factory.

```scala mdoc
promql(Signal.quantile(Latency)(0.99, Latency.route === Route.Checkout))
```

`Signal.fractionAbove` is exact: `bound` must be one of the histogram's bucket boundaries (given in the histogram's
own type, here `Double` seconds), and the value is one minus the share of the `le` bucket. That makes it the better
fit for SLO-style alerts ("at most 1% slower than 300ms").

```scala mdoc
promql(Signal.fractionAbove(Latency)(0.3, Filter.All()))
Alert.Ratio.from("slow", "slow", Signal.fractionAbove(Latency)(0.2, Filter.All()), 5.minutes, critical = Percent(1))
```

`Signal.mean` is the sum of the observations divided by their number:

```scala mdoc
promql(Signal.mean(Latency)(Filter.All()))
```

`Signal.max` is the largest observation. Prometheus' classic histograms don't keep it, so as a value it is the upper
bound of the highest bucket with observations; alert thresholds must be bucket bounds, see
[Signal.max](/alerts/grouping-missing-data#signal-max).

```scala mdoc
promql(Signal.max(Latency)(Filter.All()))
```

`Signal.sum` is the sum of the observations, in the histogram's unit, e.g. bytes transferred. It has no value where
the histogram's series don't exist. Alert on it with `Alert.Expr`, alone or in a composite.

```scala mdoc
promql(Signal.sum(Latency)(Filter.All()))
```

Measures and fractions have no value without observations in the window, so they never fire on idle traffic;
`minEvents` on the alert raises that cutoff.

## Gauges and up-down counters

Level signals combine series in the one way PromQL (per series, then across series) and Datadog (across series, then
over time) agree on. Group by a label where the total isn't what you want.

```scala mdoc
promql(Signal.last(InFlight)(Filter.All()))
promql(Signal.avgOverTime(InFlight)(InFlight.route === Route.Home))
promql(Signal.maxOverTime(Temperature)(Filter.All()))
promql(Signal.minOverTime(Temperature)(Filter.All()))
```

| Signal          | PromQL                          | Datadog                          |
|-----------------|---------------------------------|----------------------------------|
| `last`          | `sum(last_over_time(...))`      | `last(window):sum:m{...}`        |
| `avgOverTime`   | `sum(avg_over_time(...))`       | `avg(window):sum:m{...}`         |
| `maxOverTime`   | `max(max_over_time(...))`       | `max(window):max:m{...}`         |
| `minOverTime`   | `min(min_over_time(...))`       | `min(window):min:m{...}`         |

A level group has data once one of its series has a value in the window. `minEvents` doesn't apply.

## Rates

`Signal.perSecond`, `perMinute` and `perHour` turn a count into events per unit, averaged over the window.
`Signal.per(count, unit)` takes any unit of whole seconds. They are composites, so alert on them with `Alert.Expr`.

```scala mdoc
val errors = Signal.count(Requests)(Requests.status === Status.Error)
promql(Signal.perSecond(errors))
promql(Signal.perMinute(errors))
promql(Signal.perHour(errors))
promql(Signal.per(errors, 15.minutes))
```

On Datadog a rate is the window's count divided by `window / unit`, e.g. `(sum:m{...}.as_count() / 5)` per minute
over a 5 minute window.

## Which alert takes which signal

The alert cases accept signal types, not any `Signal`, so a mismatch is a type error:

| Alert           | Signal type          | Constructors |
|-----------------|----------------------|--------------|
| `Alert.Count`   | `Signal.Count[?]`    | `count` |
| `Alert.Ratio`   | `Signal.Fraction`    | `ratio`, `fractionAbove` |
| `Alert.Measure` | `Signal.Measure[A]`  | `quantile`, `mean`, `max` |
| `Alert.Level`   | `Signal.Level[A]`    | `last`, `avgOverTime`, `maxOverTime`, `minOverTime` |
| `Alert.Expr`    | `Signal`             | composites, `sum`, rates; single signals of the other cases are rejected |

```scala mdoc:fail
Alert.Measure.unsafeFrom("x", "x", Signal.last(Temperature)(Filter.All()), 5.minutes, critical = 30.0)
```

```scala mdoc
Alert.Expr.from("x", "x", Signal.count(Requests)(Filter.All()), 5.minutes, critical = 1)
```

## Inspecting a signal

Signals are plain data. A few accessors are useful when writing renderers or tests:

```scala mdoc
val ratio = Signal.ratio(Requests)(Filter.All(), Requests.status === Status.Error)
ratio.metrics.map(_.name)
ratio.leaves.size
ratio.validate
Signal.quantile(Latency)(1.5, Filter.All()).validate
```

`validate` lists problems that make a signal unusable; the alert factories call it. `groupable(label)` tells whether
every leaf's metric declares a label (see [Grouping](/alerts/grouping-missing-data)), and `bases` lists the leaves a
group needs base data of to have data (see [Composite signals](/alerts/composite-signals#semantics)).

For grouped PromQL, `PromQLSignal.signal(s, shape)` takes a `Shape` (range, `by` labels, extra matchers, offset)
and returns an `Either`, since a grouped `orZero` needs the expected groups. `unsafeSignal` throws instead.

```scala mdoc
import oac4s.promql.{Range, Shape}
PromQLSignal.signal(Signal.count(Requests)(Filter.All()), Shape(Range.Fixed(5.minutes), by = List("route")))
```

Next: [grouping and missing data](/alerts/grouping-missing-data).
