# Grouping and missing data

By default an alert sums everything its filter matches into one value. `groupBy` evaluates it separately per
combination of label values instead, with one alert instance each. `onMissingData` decides what happens to a
group that has no data.

## Metrics used on this page

```scala mdoc:silent
import oac4s.{Buckets, CounterDef, HistogramDef, LabelCodec, StringValued, ValueKind}
import oac4s.alerts.*
import oac4s.filter.*
import scala.concurrent.duration.*

enum Route(val labelValue: String) extends StringValued derives LabelCodec:
  case Home     extends Route("/")
  case Checkout extends Route("/checkout")

enum Status derives LabelCodec:
  case Ok, Error

enum Region derives LabelCodec:
  case Eu, Us, Apac

object HttpRequests extends CounterDef[Long]("http.requests", ValueKind.LongKind):
  val route  = label[Route]("route")
  val status = label[Status]("status")
  val region = label[Region]("region")
  val pod    = label[String]("pod")            // open: values only known at runtime

object HttpDuration
    extends HistogramDef[Double]("http.duration", Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("s"))(0.1, 0.5, 1.0, 2.0)):
  val route = label[Route]("route")

object Jobs extends CounterDef[Long]("jobs", ValueKind.LongKind):
  val status = label[Status]("status")
```

## groupBy

```scala mdoc:silent
val errorRate = Alert.Ratio.unsafeFrom(
  id          = "http-error-rate",
  description = "Error rate per route and region",
  signal      = Signal.ratio(HttpRequests)(Filter.All(), HttpRequests.status === Status.Error),
  window      = 15.minutes,
  critical    = Percent(5),
  minEvents   = Some(50),
  groupBy     = List(HttpRequests.route, HttpRequests.region)
)
```

Each combination of `route` and `region` is evaluated on its own: `sum by (route, region)` in PromQL and
multi-dimensional rules on Grafana, ` by {route,region}` on Datadog. The `minEvents` cutoff also applies per group.

```scala mdoc
errorRate.groupKeys
oac4s.alerts.grafana.PromQLSignal.query(errorRate)
```

### Expected groups

With closed labels the set of possible groups is known up front: the cross product of the labels' value sets.

```scala mdoc
errorRate.expectedGroups.map(_.size)
errorRate.expectedGroups.map(_.take(2))
```

Backends use it to tell "a group that never reported" apart from "a group that doesn't exist": a route that stops
serving entirely is missing data, not silently absent. An ungrouped alert has a single empty group. At most
`Alert.MaxGroups` (1000) groups are supported, since Prometheus has no list of reporting groups and the expected
groups are spelled out in the query.

### Rules

- Labels must belong to the signal's metric. `groupBy` takes `Label[?, ?]` values, so a label of another metric is a
  validation error, not a type error.
- A label may be listed once.
- Across metrics (in an `Alert.Expr`), group by a shared `LabelKey` that every metric declares, see
  [Composite signals](/alerts/composite-signals#grouping-across-metrics).

```scala mdoc
Alert.Count.from(
  id          = "jobs-by-route",
  description = "Failed jobs",
  signal      = Signal.count(Jobs)(Jobs.status === Status.Error),
  window      = 5.minutes,
  critical    = 10,
  groupBy     = List(HttpRequests.route, Jobs.status, Jobs.status)
)
```

```scala mdoc
Alert.Count.from(
  id          = "too-many-groups",
  description = "Too many groups",
  signal      = Signal.count(HttpRequests)(Filter.All()),
  window      = 5.minutes,
  critical    = 10,
  groupBy     = List(HttpRequests.pod, HttpRequests.route)
).map(_.expectedGroups)
```

The last one is valid: grouping by the open `pod` label works, but `expectedGroups` is `None`, since its groups are
only known once observed.

## Missing data

A group has no data when it has fewer than `max(1, minEvents)` base events in the window. Base events are the
signal's events: the `base` of a ratio, the observations of a histogram statistic, the matching events of a count.
For gauges and up-down counters a group has data once one of its series has a value. For composites, every leaf
not under `orZero` needs base data.

`OnMissingData` mirrors Datadog's `on_missing_data`:

| Variant        | Meaning                                                                  | Default for |
|----------------|--------------------------------------------------------------------------|-------------|
| `Default`      | counts evaluate as zero; other signals keep their last state             | `Alert.Count` |
| `Resolve`      | the group resolves                                                       | `Ratio`, `Measure`, `Level`, `Expr` |
| `ShowNoData`   | the group shows as no data, without notifying where the backend can tell the two apart | |
| `NotifyNoData` | the group shows as no data, and notifies                                 | |

How backends implement them:

| Variant        | Grafana                                                                          | Datadog |
|----------------|----------------------------------------------------------------------------------|---------|
| `Default`      | counts zero-filled for every expected group, `noDataState: OK`; others `KeepLast` | `default`, counts wrapped in `default_zero(...)` |
| `Resolve`      | `noDataState: OK`, missing series resolve after 1 evaluation                     | `resolve` |
| `ShowNoData`   | as `Resolve`, plus a companion `<id> no data` rule labelled `oac4s_notify=false` | `show_no_data` |
| `NotifyNoData` | as `Resolve`, plus a companion `<id> no data` rule                               | `show_and_notify_no_data` |

Grafana can't show a state without notifying, so `ShowNoData` only adds a label notification policies can route on.
Details in [Grafana alert rules](/backends/grafana-alerts#missing-data) and
[Datadog monitors](/backends/datadog-monitors#grouping-and-missing-data).

```scala mdoc:silent
val checkoutSilent = Alert.Count.unsafeFrom(
  id            = "no-checkouts",
  description   = "No checkout traffic in a region",
  signal        = Signal.count(HttpRequests)(HttpRequests.route === Route.Checkout),
  window        = 10.minutes,
  critical      = 1,
  comparator    = Comparator.Below,
  groupBy       = List(HttpRequests.region)
)
```

Under `Default` a count is zero for every expected group, so a region that never reported fires too:

```scala mdoc
oac4s.alerts.grafana.PromQLSignal.query(checkoutSilent)
```

### Open labels

Grouped by an open (`String`) label, only observed groups exist. A group that never reported can't be told apart
from one that doesn't exist, so the modes that report missing groups need closed labels:

```scala mdoc
Alert.Count.from(
  id            = "pod-errors",
  description   = "Errors per pod",
  signal        = Signal.count(HttpRequests)(HttpRequests.status === Status.Error),
  window        = 5.minutes,
  critical      = 10,
  groupBy       = List(HttpRequests.pod),
  onMissingData = OnMissingData.NotifyNoData
)
```

The same holds for `orZero` in a composite grouped by an open label. Under `Default`, a count grouped by an open
label isn't zero-filled: there is nothing to fill.

## Signal.max

```scala mdoc:silent
val slowest = Alert.Measure.unsafeFrom(
  id            = "http-max-latency",
  description   = "Slowest request per route",
  signal        = Signal.max(HttpDuration)(Filter.All()),
  window        = 30.minutes,
  warning       = Some(0.5),
  critical      = 1.0,             // must be a bucket bound
  groupBy       = List(HttpDuration.route),
  onMissingData = OnMissingData.NotifyNoData
)
```

`Signal.max` is the largest observation. Datadog distributions keep it exactly. Prometheus classic histograms don't,
so a max alert takes bucket bounds as thresholds and only `Comparator.Above`: "max > b" is then exactly "some
observation is above b", which every backend evaluates the same way. On Grafana the rule compares the number of
observations above the bound with zero:

```scala mdoc
oac4s.alerts.grafana.PromQLSignal.query(slowest)
```

Other thresholds, or `Below`, are rejected:

```scala mdoc
Alert.Measure.from(
  id          = "max-below",
  description = "max",
  signal      = Signal.max(HttpDuration)(Filter.All()),
  window      = 5.minutes,
  critical    = 0.75,
  comparator  = Comparator.Below
)
```

As a value (dashboards, the testkit's `value`) it is the upper bound of the highest bucket with observations, like
`histogram_quantile(1, ...)`.

Next: [composite signals](/alerts/composite-signals).
