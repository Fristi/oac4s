# Grafana dashboards

The `dashboardsGrafana` module renders a [dashboard](/dashboards/dashboards) with the
[Grafana Foundation SDK](https://github.com/grafana/grafana-foundation-sdk). Its queries are the same PromQL the
[Grafana alert rules](/backends/grafana-alerts) use, so a panel shows exactly what an alert evaluates.

```scala
libraryDependencies += "oac4s" %% "dashboardsgrafana" % "@VERSION@"
```

## A dashboard to render

```scala mdoc:silent
import _root_.squants.time.{Milliseconds, Seconds, Time}
import oac4s.*
import oac4s.alerts.*
import oac4s.dashboards.*
import oac4s.dashboards.grafana.*
import oac4s.filter.*
import oac4s.grafana.GrafanaDatasource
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
  val service = label(ServiceKey)

object Latency
    extends HistogramDef[Time](
      "http.duration",
      Buckets.unsafeFrom(SquantsKinds.double(Seconds, "s"))(Milliseconds(100), Milliseconds(300), Seconds(1))
    ):
  val route   = label[Route]("route")
  val env     = label(EnvKey)
  val tenant  = label(TenantKey)
  val service = label(ServiceKey)

val failureRate = Alert.Ratio.unsafeFrom(
  id          = "http-failure-rate",
  description = "HTTP failure rate",
  signal      = Signal.ratio(Requests)(base = Filter.All(), subset = Requests.outcome === Outcome.Failed),
  window      = 15.minutes,
  warning     = Some(Percent(2)),
  critical    = Percent(5)
)

val dashboard = Dashboard.unsafeFrom(
  uid       = "http",
  title     = "HTTP",
  tags      = List("oac4s"),
  variables = List(
    Variable(EnvKey, multi = false, includeAll = false, defaults = List(Env.Prod)),
    Variable(TenantKey),
    Variable(ServiceKey, title = Some("Service"))
  ),
  rows = List(
    Row("Traffic", List(
      Widget.Stat("Requests/s", Series.rate(Requests)(Filter.All())),
      Widget.TimeSeries("By outcome", List(Series.rate(Requests)(Requests.route === Route.Home, Requests.outcome)), width = 18),
      Widget.forAlert(failureRate)
    )),
    Row("Latency", List(
      Widget.TimeSeries("p99",
        List(Series.of(Signal.quantile(Latency)(0.99, Filter.All()))(Latency.route)),
        thresholds = List(Threshold.of(Latency)(Milliseconds(500), Severity.Warning), Threshold.of(Latency)(Seconds(2)))),
      Widget.heatmap(Latency)("Distribution")
    ), collapsed = true)
  )
)
```

## Rendering

`GrafanaDashboardRenderer` takes the data source every panel queries:

```scala mdoc:silent
val renderer = GrafanaDashboardRenderer(GrafanaDatasource.Prometheus(uid = "prom"))
```

| Method | Returns |
|---|---|
| `render(dashboard)` | the SDK's `com.grafana.foundation.dashboard.Dashboard` |
| `renderJson(dashboard)` | the dashboard JSON model (what Grafana's "Export" shows) |
| `provisioningJson(dashboard, folderUid = None, overwrite = true)` | the body for `POST /api/dashboards/db` |
| `writeTo(path, dashboard)` | writes `renderJson` to a file and returns the path |

```scala mdoc
val sdk = renderer.render(dashboard)
sdk.uid
sdk.title
renderer.provisioningJson(dashboard, folderUid = Some("http-folder")).take(80)
```

Rather than posting the JSON yourself, commit it to a [lock dir](/provisioning/lock-dir) and let the provisioner
reconcile it, or deploy it with [Pulumi](/provisioning/pulumi).

## Data sources

`GrafanaDatasource` (module `grafana`, shared with the alert renderer) is a sealed trait. Its case fixes the query
language: `GrafanaDatasource.Prometheus(uid)` means PromQL, for Prometheus, Mimir or Grafana Cloud Metrics. Its
`ref` is the SDK `DataSourceRef` (`type: prometheus`, `uid`).

The renderer is `GrafanaDashboardRenderer[D <: GrafanaDatasource](datasource: D)(using SeriesQuery[D])`. A
`SeriesQuery[D]` compiles series, heatmap buckets and open-variable lookups into data source `D`'s query model, and
only `Prometheus` has one today. A data source without an instance doesn't compile, so a dashboard can't silently
query in the wrong language.

## Queries

Each panel queries with PromQL from `oac4s.promql`. To see them, read the panels back from the JSON (the SDK
relocates Jackson, which is used here to parse it):

```scala mdoc:silent
import com.grafana.relocated.jackson.databind.{JsonNode, ObjectMapper}
import scala.jdk.CollectionConverters.*

def panels(json: String): List[JsonNode] =
  def flat(ps: List[JsonNode]): List[JsonNode] = ps.flatMap(p => p :: flat(p.path("panels").elements.asScala.toList))
  flat(ObjectMapper().readTree(json).path("panels").elements.asScala.toList)

def describe(p: JsonNode): String =
  val pos     = p.path("gridPos")
  val targets = p.path("targets").elements.asScala.toList
  val unit    = Option(p.path("fieldConfig").path("defaults").path("unit").asText(null))
  (List(s"${p.path("type").asText}  '${p.path("title").asText}'  x=${pos.path("x")} y=${pos.path("y")} w=${pos.path("w")} h=${pos.path("h")}" +
    unit.fold("")(u => s"  unit=$u")) ++
    targets.map(t => s"    ${t.path("refId").asText}: ${t.path("expr").asText}   legend: ${t.path("legendFormat").asText}")).mkString("\n")
```

```scala mdoc
println(panels(renderer.renderJson(dashboard)).map(describe).mkString("\n"))
```

What to notice:

- **Ranges.** Series with `Window.Auto` use `$__rate_interval`: Grafana picks a range of at least four scrape
  intervals for the zoom level. `Series.over(window)` and `Widget.forAlert` use a fixed range (`[15m]` above, the
  alert's window).
- **Variable matchers.** Every query gets one regex matcher per variable that applies to the widget, e.g.
  `env=~"$env"`. Grafana expands multiple selected values, and `All` to `.*`, so both work without special cases.
  Label names follow Prometheus' naming (`service.name` becomes `service_name`).
- **Rates.** `Series.rate` is `sum(rate(...))`, with `or vector(0)` when ungrouped so an idle metric shows 0 rather
  than no data. `Series.count` uses `increase(...)` per range instead.
- **Histograms.** Quantiles are `histogram_quantile` over `_bucket`, means `_sum / _count`, and the heatmap plots
  `sum by (le) (rate(..._bucket[$__rate_interval]))` in Grafana's `heatmap` format.
- **Legends.** The legend is the series' `withLegend` prefix, or the signal's name (`p99`, `mean`, `max`, `ratio`,
  `> 0.3`, `last <metric>`, ...), followed by `{{label}}` for each `by` label. A grouped count has no prefix: its
  label values say it all.
- **Ref ids.** Queries are `A` to `Z`, then `AA`, `AB`, ... (`GrafanaDashboardRenderer.refId`).

`PromQLSeries.expr(series, scope)` and `PromQLSeries.legend(series)` give the expression and legend of one series
directly:

```scala mdoc
PromQLSeries.expr(
  Series.expr(Signal.count(Requests)(Requests.outcome === Outcome.Failed).orZero / Signal.count(Requests)(Filter.All()))(TenantKey),
  scope = Nil
)
```

## Variables

Dashboard variables become Grafana template variables, in declaration order:

- A **closed key** becomes a `custom` variable listing the key's encoded values (commas escaped). `includeAll` adds
  an `All` option whose value is `.*`.
- An **open key** becomes a `query` variable, `label_values({__name__=~"m1|m2", <earlier variables>}, key)`, over
  the metrics of the widgets it filters. It refreshes on time range change and sorts alphabetically.
- The current selection is the `defaults`; without them `All` when `includeAll`, otherwise the first value (for an
  open key, the first value Grafana finds).

```scala mdoc:silent
val templating = ObjectMapper().readTree(renderer.renderJson(dashboard)).path("templating").path("list").elements.asScala.toList
```

```scala mdoc
println(templating.map(v => s"${v.path("type").asText} ${v.path("name").asText}: query=${v.path("query")} multi=${v.path("multi")} includeAll=${v.path("includeAll")} current=${v.path("current").path("value")}").mkString("\n"))
```

## Units

Each panel's unit comes from its series' `ValueUnit` (`GrafanaDashboardRenderer.unit`):

| `ValueUnit` | Grafana unit |
|---|---|
| `PerSecond` (rates) | `ops` |
| `Fraction` (ratios, fraction above) | `percentunit` |
| `Events`, `Number`, `Measured(None)` | `short` |
| `Measured(Some(ucum))` | mapped from UCUM, see below |

| UCUM | Grafana | UCUM | Grafana |
|---|---|---|---|
| `1` | `none` | `%` | `percent` |
| `ns`, `us`, `ms`, `s` | `ns`, `µs`, `ms`, `s` | `min`, `h`, `d` | `m`, `h`, `d` |
| `By`, `KiBy`, `MiBy`, `GiBy`, `TiBy` | `bytes`, `kbytes`, `mbytes`, `gbytes`, `tbytes` | `kBy`/`KBy`, `MBy`, `GBy`, `TBy` | `deckbytes`, `decmbytes`, `decgbytes`, `dectbytes` |
| `bit`, `bit/s`, `By/s` | `bits`, `bps`, `Bps` | `Hz`, `V`, `A`, `W`, `J`, `Cel` | `hertz`, `volt`, `amp`, `watt`, `joule`, `celsius` |

Any other UCUM unit is shown as a suffix, with annotation braces removed:

```scala mdoc
GrafanaDashboardRenderer.unit(ValueUnit.Measured(Some("ms")))
GrafanaDashboardRenderer.unit(ValueUnit.Measured(Some("{request}")))
```

The heatmap's y axis uses the histogram's unit the same way.

## Thresholds and stats

Thresholds become absolute steps: green below the lowest, then orange for `Warning` and red for `Critical`, sorted
by value. Time series draw them as dashed lines. A `Stat` panel reduces with Grafana's `lastNotNull`, `mean`, `max`,
`min` or `sum` (for `Reduce.Last` .. `Reduce.Sum`) and shows an area graph behind the number.

## Layout

Panels are placed explicitly, so the output is deterministic and diffs cleanly:

- Each row is a 24-wide, 1-high row panel on a new line.
- Widgets flow left to right. A widget that doesn't fit in the remaining columns wraps to a new line below the
  tallest widget of the current line.
- The next row starts below the tallest widget of the last line.
- A `collapsed` row keeps its panels inside the row panel; they keep their positions and the next row starts right
  below the row header.
- `repeat` sets the row's `repeat` to the variable's name.
- Panel ids count up from 1 in order, rows included.

In the output above, `Requests/s` (6 wide) and `By outcome` (18) fill the first line, the alert widget wraps to
`y=9`, and the collapsed `Latency` row holds `p99` and `Distribution` side by side.

## Generated JSON

`sbt grafanaGenerate` renders the [example](/example/walkthrough) dashboard into
`example/grafana/generated/oac4s-example/dashboards/oac4s-example.json`. An excerpt, the first two panels:

```json
{
  "uid" : "oac4s-example",
  "title" : "oac4s example",
  "tags" : [ "oac4s" ],
  "time" : { "from" : "now-6h", "to" : "now" },
  "refresh" : "1m",
  "panels" : [ {
    "type" : "row",
    "collapsed" : false,
    "title" : "HTTP",
    "gridPos" : { "h" : 1, "w" : 24, "x" : 0, "y" : 0 },
    "id" : 1,
    "panels" : [ ]
  }, {
    "type" : "stat",
    "id" : 2,
    "targets" : [ {
      "datasource" : { "type" : "prometheus", "uid" : "prometheus" },
      "expr" : "(sum(rate(http_server_request_duration_seconds_count[$__rate_interval])) or vector(0))",
      "legendFormat" : "http.server.request.duration",
      "range" : true,
      "refId" : "A"
    } ],
    "title" : "Requests/s",
    "gridPos" : { "h" : 4, "w" : 6, "x" : 0, "y" : 1 },
    "options" : {
      "graphMode" : "area",
      "reduceOptions" : { "values" : false, "calcs" : [ "lastNotNull" ] }
    },
    "fieldConfig" : { "defaults" : { "unit" : "ops" } }
  } ]
}
```

The same dashboard, rendered here:

```scala mdoc
import oac4s.example.monitoring.ExampleDashboard
println(panels(GrafanaDashboardRenderer(GrafanaDatasource.Prometheus("prometheus")).renderJson(ExampleDashboard.dashboard)).map(describe).mkString("\n"))
```
