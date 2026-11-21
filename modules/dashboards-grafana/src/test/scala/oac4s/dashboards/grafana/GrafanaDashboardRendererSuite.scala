package oac4s.dashboards.grafana

import io.circe.{ACursor, Json}
import io.circe.parser.parse
import oac4s.dashboards.*
import oac4s.filter.*
import oac4s.grafana.GrafanaDatasource

class GrafanaDashboardRendererSuite extends munit.FunSuite:
  private val renderer = GrafanaDashboardRenderer(GrafanaDatasource.Prometheus("prom"))
  import HttpDashboard.dashboard

  private val json = parse(renderer.renderJson(dashboard)).fold(throw _, identity)
  private def panels = json.hcursor.downField("panels").values.get.toList
  private def panel(title: String): ACursor =
    def find(ps: List[Json]): Option[Json] = ps.flatMap { p =>
      if p.hcursor.get[String]("title").contains(title) then List(p)
      else p.hcursor.downField("panels").values.toList.flatMap(ps => find(ps.toList))
    }.headOption
    find(panels).getOrElse(fail(s"no panel $title")).hcursor
  private def expr(p: ACursor, i: Int = 0) = p.downField("targets").downN(i).get[String]("expr").toOption.get
  private def gridPos(p: ACursor) = List("x", "y", "w", "h").map(k => p.downField("gridPos").get[Int](k).toOption.get)

  test("variables list the label key's closed value set"):
    val vs  = json.hcursor.downField("templating").downField("list")
    val env = vs.downN(0)
    assertEquals(env.get[String]("type"), Right("custom"))
    assertEquals(env.get[String]("name"), Right("env"))
    assertEquals(env.get[String]("query"), Right("prod,staging"))
    assertEquals(env.get[Boolean]("multi"), Right(false))
    assertEquals(env.downField("current").get[String]("value"), Right("prod"))
    val tenant = vs.downN(1)
    assertEquals(tenant.get[Boolean]("includeAll"), Right(true))
    assertEquals(tenant.get[String]("allValue"), Right(".*"))
    assertEquals(tenant.downField("current").get[String]("value"), Right("$__all"))

  test("series are scoped by every variable and grouped by their labels"):
    val m     = "http_requests_total"
    val scope = """env=~"$env",tenant=~"$tenant""""
    val p     = panel("By outcome")
    assertEquals(expr(p), s"""sum by (outcome) (rate($m{route="Home",$scope}[$$__rate_interval]))""")
    assertEquals(p.downField("targets").downN(0).get[String]("legendFormat"), Right("{{outcome}}"))
    assertEquals(p.downField("fieldConfig").downField("defaults").get[String]("unit"), Right("ops"))
    assertEquals(expr(panel("Requests/s")), s"""(sum(rate($m{$scope}[$$__rate_interval])) or vector(0))""")
    assertEquals(panel("Requests/s").get[String]("type"), Right("stat"))

  test("alert widget uses the alert's window, ratio unit and thresholds"):
    val p = panel("HTTP failure rate")
    assert(expr(p).contains("[15m]"), expr(p))
    val defaults = p.downField("fieldConfig").downField("defaults")
    assertEquals(defaults.get[String]("unit"), Right("percentunit"))
    val steps = defaults.downField("thresholds").downField("steps").values.get.toList
    assertEquals(steps.map(_.hcursor.get[Option[Double]]("value").toOption.flatten), List(None, Some(0.02), Some(0.05)))
    assertEquals(steps.map(_.hcursor.get[String]("color").toOption.get), List("green", "orange", "red"))

  test("histogram widgets: measured unit, squants thresholds, heatmap of bucket rates"):
    val p = panel("p99")
    assert(expr(p).startsWith("histogram_quantile(0.99, sum by (le, route) (rate(http_duration_seconds_bucket{"), expr(p))
    assertEquals(p.downField("fieldConfig").downField("defaults").get[String]("unit"), Right("s"))
    val steps = p.downField("fieldConfig").downField("defaults").downField("thresholds").downField("steps").values.get.toList
    assertEquals(steps.flatMap(_.hcursor.get[Double]("value").toOption), List(0.5, 2.0))
    assertEquals(p.downField("targets").downN(0).get[String]("legendFormat"), Right("p99 {{route}}"))
    val h = panel("Distribution")
    assertEquals(h.get[String]("type"), Right("heatmap"))
    assertEquals(h.downField("targets").downN(0).get[String]("format"), Right("heatmap"))
    assert(expr(h).startsWith("sum by (le) (rate(http_duration_seconds_bucket{"), expr(h))
    // SDK defaults (`ge: 0`, color `min`/`max: 0`) would hide every cell
    val opts = h.downField("options")
    assertEquals(opts.downField("filterValues").keys.map(_.toList), Some(List("le")))
    assert(opts.downField("color").get[Double]("max").isLeft)

  test("layout: rows start on a new line, widgets wrap at 24 columns, collapsed rows hold their panels"):
    assertEquals(panels.map(_.hcursor.get[String]("type").toOption.get), List("row", "stat", "timeseries", "timeseries", "row"))
    assertEquals(gridPos(panel("Traffic")), List(0, 0, 24, 1))
    assertEquals(gridPos(panel("Requests/s")), List(0, 1, 6, 4))
    assertEquals(gridPos(panel("By outcome")), List(6, 1, 18, 8))
    assertEquals(gridPos(panel("HTTP failure rate")), List(0, 9, 12, 8))
    assertEquals(gridPos(panel("Latency")), List(0, 17, 24, 1))
    assertEquals(panel("Latency").downField("panels").values.get.size, 2)
    assertEquals(gridPos(panel("Distribution")), List(12, 18, 12, 8))

  test("provisioning body wraps the dashboard"):
    val body = parse(renderer.provisioningJson(dashboard, folderUid = Some("f"))).fold(throw _, identity).hcursor
    assertEquals(body.downField("dashboard").get[String]("uid"), Right("http"))
    assertEquals(body.get[String]("folderUid"), Right("f"))
    assertEquals(body.get[Boolean]("overwrite"), Right(true))

  test("units: UCUM to Grafana ids, unknown units as a suffix"):
    assertEquals(GrafanaDashboardRenderer.unit(ValueUnit.Measured(Some("ms"))), "ms")
    assertEquals(GrafanaDashboardRenderer.unit(ValueUnit.Measured(Some("By"))), "bytes")
    assertEquals(GrafanaDashboardRenderer.unit(ValueUnit.Measured(Some("{request}"))), "suffix: request")
    assertEquals(GrafanaDashboardRenderer.refId(27), "AB")

  test("composite series: grouped by a shared key, orZero over the key's values, counts per window"):
    import oac4s.alerts.Signal
    val failed   = Signal.count(Requests)(Requests.outcome === Outcome.Failed)
    val requests = Signal.count(Requests)(Filter.All())
    val s        = Series.expr(failed.orZero / requests * 100)(TenantKey).withLegend("failed %")
    val inc      = (f: String) => s"""sum by (tenant) (increase(http_requests_total{$f}[$$__rate_interval]))"""
    val zero     = """(label_replace(vector(1), "tenant", "Acme", "", "") or label_replace(vector(1), "tenant", "Globex", "", "")) * 0"""
    assertEquals(
      PromQLSeries.expr(s, Nil),
      s"""(((${inc("outcome=\"failed\"")} or ($zero)) / on(tenant) ${inc("")}) * 100)""".replace("{}", "")
    )
    assertEquals(PromQLSeries.legend(s), "failed % {{tenant}}")
    assertEquals(s.unit, ValueUnit.Number)
    assertEquals(Series.expr(Signal.perSecond(requests))().unit, ValueUnit.PerSecond)

  test("composite series across metrics need shared keys"):
    import oac4s.alerts.Signal
    val s = Series.expr(Signal.count(Requests)(Filter.All()) / Signal.count(Jobs)(Filter.All()))(TenantKey)
    val d = Dashboard.from("x", "x", rows = List(Row("r", List(Widget.TimeSeries("t", List(s))))))
    assert(d.left.exists(_.contains("tenant is not a label of http.requests, jobs.run")), d)

  test("level series: over-time statistic per series, combined across series, named in the legend"):
    import oac4s.signal.Signal
    val s = Series.of(Signal.last(Connections)(Filter.All()))(Connections.route)
    val d = Dashboard.from("conns", "Conns", List(Row("r", List(Widget.TimeSeries("Conns", List(s))))), variables = List(Variable(EnvKey), Variable(TenantKey)))
    val all = parse(renderer.renderJson(d.toOption.get)).fold(throw _, identity).hcursor.downField("panels").values.get.toList
    val q   = all.find(_.hcursor.get[String]("title").contains("Conns")).getOrElse(fail("no panel")).hcursor
    assertEquals(
      expr(q),
      """sum by (route) (last_over_time(http_connections{env=~"$env",tenant=~"$tenant"}[$__rate_interval]))"""
    )
    assertEquals(q.downField("targets").downN(0).get[String]("legendFormat"), Right("last http.connections {{route}}"))

class GrafanaOpenVariableSuite extends munit.FunSuite:
  private val renderer = GrafanaDashboardRenderer(GrafanaDatasource.Prometheus("prom"))
  private val JobKey   = oac4s.LabelKey[String]("service.job")

  object Heap extends oac4s.GaugeDef[Long]("heap.used", oac4s.ValueKind.LongKind, unit = Some("By")):
    val env = label(EnvKey)
    val job = label(JobKey)

  test("an open key becomes a query variable over the dashboard's metrics, narrowed by earlier variables"):
    val s = Series.of(oac4s.signal.Signal.last(Heap)(Filter.All()))(Heap.job)
    val d = Dashboard.unsafeFrom("heap", "Heap", List(Row("r", List(Widget.TimeSeries("Heap", List(s))))), variables = List(Variable(EnvKey), Variable(JobKey)))
    val vars = parse(renderer.renderJson(d)).fold(throw _, identity).hcursor.downField("templating").downField("list").values.get.toList
    val job  = vars.find(_.hcursor.get[String]("name").contains("service_job")).get.hcursor
    assertEquals(job.get[String]("type"), Right("query"))
    assertEquals(job.get[String]("query"), Right("label_values({__name__=~\"heap_used_bytes\",env=~\"$env\"}, service_job)"))
    assert(vars.exists(_.hcursor.get[String]("type").contains("custom")))
