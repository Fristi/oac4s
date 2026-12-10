# Dashboards

The `dashboards` module describes dashboards as pure data over the same metric definitions and `Signal`s you alert
on. A dashboard is backend-neutral: [Grafana dashboards](/dashboards/grafana) shows how it becomes Grafana JSON.

```scala
libraryDependencies += "oac4s" %% "dashboards" % "@VERSION@"
```

A dashboard is built from four pieces:

| Piece | What it is |
|---|---|
| `Variable` | A dashboard-wide filter on a shared `LabelKey` (env, tenant, ...) |
| `Series` | One plotted query: a signal over time, optionally split by labels |
| `Widget` | A tile: `TimeSeries`, `Stat`, `Heatmap` or `Text` |
| `Row` | A titled group of widgets |

`Dashboard.from` puts them together and validates the whole thing.

## The metrics

The examples on this page use these definitions. `EnvKey` and `TenantKey` are shared label keys, the same
[contextual labels](/metrics/contextual-labels) that `LabelScope` fills in. `ServiceKey` is an open key: its values
are only known at runtime.

```scala mdoc:silent
import _root_.squants.time.{Milliseconds, Seconds, Time}
import oac4s.*
import oac4s.alerts.*
import oac4s.dashboards.*
import oac4s.filter.*
import oac4s.squants.SquantsKinds
import scala.concurrent.duration.*

enum Env(val labelValue: String) extends StringValued derives LabelCodec:
  case Prod    extends Env("prod")
  case Staging extends Env("staging")

enum Tenant derives LabelCodec:
  case Acme, Globex

enum Route derives LabelCodec:
  case Home, Checkout

enum Outcome(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok     extends Outcome("ok")
  case Failed extends Outcome("failed")

val EnvKey     = LabelKey[Env]("env")
val TenantKey  = LabelKey[Tenant]("tenant")
val ServiceKey = LabelKey[String]("service.name")

object Requests extends CounterDef[Long]("http.requests", ValueKind.LongKind):
  val route   = label[Route]("route")
  val outcome = label[Outcome]("outcome")
  val env     = label(EnvKey)
  val tenant  = label(TenantKey)

object Latency
    extends HistogramDef[Time](
      "http.duration",
      Buckets.unsafeFrom(SquantsKinds.double(Seconds, "s"))(Milliseconds(100), Milliseconds(300), Seconds(1))
    ):
  val route  = label[Route]("route")
  val env    = label(EnvKey)
  val tenant = label(TenantKey)

object Connections extends GaugeDef[Long]("http.connections", ValueKind.LongKind, unit = Some("{connection}")):
  val route  = label[Route]("route")
  val env    = label(EnvKey)
  val tenant = label(TenantKey)

/** Has no tenant label. */
object Jobs extends CounterDef[Long]("jobs.run", ValueKind.LongKind):
  val env = label(EnvKey)

val failureRate = Alert.Ratio.unsafeFrom(
  id          = "http-failure-rate",
  description = "HTTP failure rate",
  signal      = Signal.ratio(Requests)(base = Filter.All(), subset = Requests.outcome === Outcome.Failed),
  window      = 15.minutes,
  warning     = Some(Percent(2)),
  critical    = Percent(5)
)
```

## Variables

A `Variable` is built from a shared `LabelKey`:

```scala
Variable(
  key,                    // LabelKey[V]
  title      = None,      // shown label; defaults to the key
  multi      = true,      // allow selecting several values
  includeAll = true,      // offer an "All" option
  defaults   = Nil        // initially selected values (List[V])
)
```

```scala mdoc
val env    = Variable(EnvKey, multi = false, includeAll = false, defaults = List(Env.Prod))
val tenant = Variable(TenantKey)
val svc    = Variable(ServiceKey, title = Some("Service"))

env.name
env.options
env.defaultValues
svc.name
svc.options
```

- **Closed keys** (`LabelKey[Env]`) list their options from the key's `LabelCodec`, so the dashboard needs no query
  to find them.
- **Open keys** (`LabelKey[String]`) have `options == None`. The backend looks the values up (Grafana uses a
  `label_values` query, narrowed by the variables declared before it).
- `name` is the key with every character outside `[a-zA-Z0-9_]` replaced by `_` (`service.name` becomes
  `service_name`).
- `defaults` empty selects all, or the first value when `includeAll = false`. More than one default needs
  `multi = true`.

Every metric widget is filtered by every variable. A widget whose metric has no label of a variable's key is a
validation error, unless the widget lists the key in `ignoreVariables`:

```scala mdoc:silent
val jobsWidget = Widget.TimeSeries("Jobs", List(Series.rate(Jobs)(Filter.All())), ignoreVariables = Set(TenantKey))
```

`Text` widgets query nothing, so variables never apply to them.

## Series

A `Series` is a signal evaluated over time. Group-by labels must belong to the signal's metric; that is checked at
compile time.

| Constructor | Plots | Unit |
|---|---|---|
| `Series.rate(m)(filter, by*)` | events per second (counter increments, histogram observations) | `PerSecond` |
| `Series.count(m)(filter, by*)` | events per point's window | `Events` |
| `Series.of(signal)(by*)` | any single-metric signal (ratio, quantile, mean, max, last, ...) | from the signal |
| `Series.expr(signal)(by*)` | a [composite signal](/alerts/composite-signals); `by` are labels or shared keys | `Number`, or `PerSecond` for `Signal.perSecond` |

```scala mdoc:silent
val rps      = Series.rate(Requests)(Filter.All(), Requests.outcome)
val p99      = Series.of(Signal.quantile(Latency)(0.99, Filter.All()))(Latency.route)
val ratio    = Series.of(Signal.ratio(Requests)(base = Filter.All(), subset = Requests.outcome === Outcome.Failed))()
val conns    = Series.of(Signal.maxOverTime(Connections)(Filter.All()))(Connections.route)
val failedPc = Series.expr(
  Signal.count(Requests)(Requests.outcome === Outcome.Failed).orZero / Signal.count(Requests)(Filter.All()) * 100
)(TenantKey).withLegend("failed %")
```

```scala mdoc
List(rps, p99, ratio, conns, failedPc).map(_.unit)
```

Two modifiers:

- `withLegend(text)` sets a legend prefix; the values of the `by` labels follow it.
- `over(window)` computes each point over a fixed window (`Window.Fixed`) instead of `Window.Auto`, which lets the
  backend pick a range from the zoom level.

Grouping by a foreign label does not compile:

```scala mdoc:fail
Series.rate(Requests)(Filter.All(), Latency.route)
```

Neither does filtering on one:

```scala mdoc:fail
Series.rate(Requests)(Latency.route === Route.Home)
```

Gauges and up-down counters have values, not events, so `Series.rate` doesn't accept them; use `Series.of` with a
level signal (`Signal.last`, `avgOverTime`, `maxOverTime`, `minOverTime`):

```scala mdoc:fail
Series.rate(Connections)(Filter.All())
```

## Widgets

Width is in grid columns, 24 per row; height is in grid units.

| Widget | Defaults | Notes |
|---|---|---|
| `Widget.TimeSeries(title, series, thresholds, description, width, height, ignoreVariables)` | 12 x 8 | Lines over time. All series must have the same unit. |
| `Widget.Stat(title, series, reduce, thresholds, description, width, height, ignoreVariables)` | 6 x 4 | One number: the series reduced with `Reduce.Last` (default), `Mean`, `Max`, `Min` or `Sum`. |
| `Widget.heatmap(h)(title, filter, description, width, height, ignoreVariables)` | 12 x 8 | Bucket rates of a histogram over time. `filter` defaults to `Filter.All()` and must be on `h`. |
| `Widget.Text(title, markdown, width, height)` | 24 x 3 | Markdown, e.g. a runbook link. |
| `Widget.forAlert(alert, width, height, ignoreVariables)` | 12 x 8 | A `TimeSeries` of the alert's signal. |

```scala mdoc:silent
val stat      = Widget.Stat("Requests/s", Series.rate(Requests)(Filter.All()), reduce = Reduce.Mean)
val byOutcome = Widget.TimeSeries("By outcome", List(rps), width = 18)
val heat      = Widget.heatmap(Latency)("Distribution", filter = Latency.route === Route.Checkout)
val runbook   = Widget.Text("Runbook", "See [the wiki](https://example.com/runbook).")
```

`Widget.heatmap` is the only way to build a `Heatmap`; its filter must be on the same histogram:

```scala mdoc:fail
Widget.heatmap(Latency)("h", Requests.route === Route.Home)
```

`Widget.forAlert` plots what an alert watches: the alert's signal over the alert's window (`over(alert.window)`),
its warning and critical thresholds as lines, titled with the alert's description and described as `Alert <id>`. The
alert's `groupBy` is not applied: the widget plots the signal over all series, so build a `TimeSeries` with `Series.of(signal)(labels*)`
yourself for one line per group.


```scala mdoc:silent
val alertWidget = Widget.forAlert(failureRate)
```

```scala mdoc
alertWidget.title
alertWidget.series.map(_.window)
alertWidget.thresholds.map(t => t.severity -> t.value)
```

## Thresholds

A `Threshold` is a line (time series) or colour step (stat) at a value, with a `Severity` (default `Critical`).

| Constructor | Value | Unit check |
|---|---|---|
| `Threshold.of(histogram)(value, severity)` | converted with the histogram's `ValueKind` | the metric's unit |
| `Threshold.of(gaugeOrUpDown)(value)` / `(value, severity)` | converted with the metric's `ValueKind` | the metric's unit |
| `Threshold.percent(Percent(5), severity)` | the fraction (`0.05`) | `Fraction` (ratio series) |
| `Threshold.raw(1.5, severity)` | as given | none: fits any widget |

Typed values are converted like recorded ones, so a threshold in milliseconds on a histogram recorded in seconds
becomes `0.5`:

```scala mdoc
Threshold.of(Latency)(Milliseconds(500)).value
Threshold.of(Latency)(Milliseconds(500), Severity.Warning).unit
Threshold.percent(Percent(5)).value
```

A value of the wrong type does not compile:

```scala mdoc:fail
Threshold.of(Latency)(5L)
```

A threshold in another unit than the widget's series is a validation error (see below).

## Rows

```scala
Row(title, widgets, collapsed = false, repeat = None)
```

Widgets flow left to right and wrap at 24 columns; each row starts on a new line. A `collapsed` row holds its
widgets folded. `repeat = Some(variable)` shows the row once per selected value of that variable, which must be one
of the dashboard's variables and allow more than one value (`multi` or `includeAll`).

## The dashboard

```scala
Dashboard.from(                       // Either[String, Dashboard]
  uid,                                // at most 40 of [a-zA-Z0-9_-]
  title,
  rows,
  variables   = Nil,
  tags        = Nil,
  description = None,
  timeRange   = 6.hours,              // the default time range shown
  refresh     = Some(1.minute)        // auto refresh, at least 1s; None disables it
)
```

`Dashboard.unsafeFrom` takes the same parameters and throws `IllegalArgumentException` with the `Left` message. Use
it for static definitions:

```scala mdoc:silent
val dashboard = Dashboard.unsafeFrom(
  uid       = "http",
  title     = "HTTP",
  tags      = List("oac4s"),
  variables = List(env, tenant),
  rows      = List(
    Row("Traffic", List(stat, byOutcome, Widget.forAlert(failureRate))),
    Row("Latency", List(
      Widget.TimeSeries("p99", List(p99),
        thresholds = List(Threshold.of(Latency)(Milliseconds(500), Severity.Warning), Threshold.of(Latency)(Seconds(2)))),
      heat
    ), collapsed = true),
    Row("Jobs", List(jobsWidget, runbook))
  )
)
```

`variablesFor(widget)` tells which variables filter a widget:

```scala mdoc
dashboard.variablesFor(byOutcome).map(_.name)
dashboard.variablesFor(jobsWidget).map(_.name)
dashboard.variablesFor(runbook).map(_.name)
```

## Validation

`Dashboard.from` collects every problem into one `Left`, prefixed with the dashboard's uid and with the widget's
title where it applies:

```scala mdoc
Dashboard.from(
  uid       = "jobs",
  title     = "Jobs",
  variables = List(env, tenant),
  rows      = List(Row("Jobs", List(Widget.TimeSeries("Jobs", List(Series.rate(Jobs)(Filter.All()))))))
)
```

```scala mdoc
Dashboard.from(
  uid       = "bad uid!",
  title     = "",
  variables = List(env, Variable(EnvKey), Variable(TenantKey, multi = false, defaults = List(Tenant.Acme, Tenant.Globex))),
  refresh   = Some(100.millis),
  rows      = List(Row("r", List(
    Widget.TimeSeries("mixed", List(rps, p99)),
    byOutcome.copy(title = "wide", width = 25),
    Widget.TimeSeries("q", List(Series.of(Signal.quantile(Latency)(1.5, Filter.All()))())),
    Widget.TimeSeries("badT", List(p99), thresholds = List(Threshold.percent(Percent(5))))
  ), repeat = Some(Variable(TenantKey))))
)
```

The full list of checks:

| Scope | Check |
|---|---|
| Dashboard | `uid` not empty, at most 40 of `[a-zA-Z0-9_-]`; `title` not empty; `timeRange` positive; `refresh` at least 1s |
| Variables | one variable per label key; unique names; at most one default without `multi`; the key has values |
| Rows | `repeat` is a dashboard variable (the same instance) and allows several values |
| Widgets | `width` in 1..24, `height` positive; every metric has a label for every variable that applies |
| Time series | at least one series; all series have the same unit |
| Series | the signal is valid (e.g. quantile in (0, 1)); it reads at least one metric; `by` keys are labels of every metric; a fixed window is at least 1ms; `orZero` needs closed grouping labels |
| Thresholds | finite; same unit as the series, unless `raw` |

`Dashboard`, `Series`, `Threshold` and `Widget.Heatmap` have private constructors, so no value skips these checks.

## Real-world example

The [example](/example/walkthrough) application's dashboard, from
`example/monitoring/src/main/scala/oac4s/example/monitoring/ExampleDashboard.scala`. It has no variables, takes the
p99 widget's thresholds from the alert it plots (`Threshold.raw` on `alert.thresholds`), and mixes histograms,
a gauge and an up-down counter:

```scala
object ExampleDashboard:
  private val latencyAlert = ExampleAlerts.p99Latency(Route.Generator)

  val dashboard: Dashboard = Dashboard.unsafeFrom(
    uid = "oac4s-example",
    title = "oac4s example",
    tags = List("oac4s"),
    rows = List(
      Row("HTTP", List(
        Widget.Stat("Requests/s", Series.rate(HttpRequestDuration)(Filter.All())),
        Widget.TimeSeries("Requests/s by route",
          List(Series.rate(HttpRequestDuration)(Filter.All(), HttpRequestDuration.route, HttpRequestDuration.status)), width = 18),
        Widget.TimeSeries("p99 latency by route",
          List(Series.of(Signal.quantile(HttpRequestDuration)(0.99, Filter.All()))(HttpRequestDuration.route)),
          thresholds = latencyAlert.thresholds.map((sev, t) => Threshold.raw(t, sev))),
        Widget.heatmap(HttpRequestDuration)("Latency distribution")
      )),
      Row("Generators", List(
        Widget.forAlert(ExampleAlerts.generatorPower),
        Widget.TimeSeries("Median power by generator",
          List(Series.of(Signal.quantile(GeneratorPower)(0.5, Filter.All()))(GeneratorPower.generator))),
        Widget.TimeSeries("Temperature by generator",
          List(Series.of(Signal.last(GeneratorTemperature)(Filter.All()))(GeneratorTemperature.generator)),
          thresholds = List(Threshold.of(GeneratorTemperature)(Celsius(95)))),
        Widget.forAlert(ExampleAlerts.generatorOverheating),
        Widget.heatmap(GeneratorPower)("Power distribution", width = 24)
      )),
      Row("Mail", List(
        Widget.TimeSeries("Unprocessed mails by mailbox",
          List(Series.of(Signal.last(UnprocessedMails)(Filter.All()))(UnprocessedMails.mailbox))),
        Widget.forAlert(ExampleAlerts.unprocessedMails)
      ))
    )
  )
```

It is a plain value, so you can inspect it:

```scala mdoc
oac4s.example.monitoring.ExampleDashboard.dashboard.rows.map(r => r.title -> r.widgets.map(_.title))
```

To add a new backend, implement `DashboardRenderer[Out]` (`def render(dashboard: Dashboard): Out`); see
[Extending](/extending). The [JVM](/blocks/jvm), [keypool](/blocks/keypool) and [Cats Effect](/blocks/cats-effect)
blocks ship ready-made dashboards built the same way.
