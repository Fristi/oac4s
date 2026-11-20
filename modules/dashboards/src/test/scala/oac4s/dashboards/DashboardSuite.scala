package oac4s.dashboards

import _root_.coulomb.Quantity
import _root_.coulomb.syntax.*
import _root_.coulomb.units.si.Second
import _root_.coulomb.units.si.prefixes.Milli
import _root_.squants.time.Milliseconds
import oac4s.{Buckets, HistogramDef}
import oac4s.alerts.*
import oac4s.coulomb.CoulombKinds
import oac4s.filter.*
import scala.concurrent.duration.*

object CoulombLatency
    extends HistogramDef[Quantity[Double, Second]](
      "rpc.duration",
      Buckets.unsafeFrom(CoulombKinds.double[Second]("s"))(0.1.withUnit[Second], 1.0.withUnit[Second])
    )

class DashboardSuite extends munit.FunSuite:
  private val vars = List(Variable(EnvKey, multi = false, includeAll = false, defaults = List(Env.Prod)), Variable(TenantKey))

  private val throughput = Widget.TimeSeries("Throughput", List(Series.rate(Requests)(Filter.All(), Requests.outcome)))
  private val p99 = Widget.TimeSeries(
    "p99",
    List(Series.of(Signal.quantile(Latency)(0.99, Filter.All()))(Latency.route)),
    thresholds = List(Threshold.of(Latency)(Milliseconds(500), Severity.Warning))
  )

  private def dash(rows: Row*) = Dashboard.from("http", "HTTP", rows.toList, variables = vars)

  test("valid dashboard; every metric widget is filtered by all variables"):
    val d = dash(Row("Traffic", List(throughput, p99, Widget.forAlert(FailureRate.alert), Widget.Text("Runbook", "see wiki"))))
    assert(d.isRight, d)
    val ok = d.toOption.get
    assertEquals(ok.variablesFor(throughput).map(_.name), List("env", "tenant"))
    assertEquals(ok.variablesFor(Widget.Text("t", "x")), Nil)

  test("a widget's metric must declare a label for every variable"):
    val jobs = Widget.TimeSeries("Jobs", List(Series.rate(Jobs)(Filter.All())))
    val err  = dash(Row("Jobs", List(jobs))).left.toOption.get
    assert(err.contains("widget 'Jobs': metric jobs.run has no label of key 'tenant' for variable tenant"), err)
    assert(!err.contains("'env'"), err)
    assert(dash(Row("Jobs", List(jobs.copy(ignoreVariables = Set(TenantKey))))).isRight)

  test("layout, units and signals are validated"):
    val mixed = Widget.TimeSeries("mixed", List(Series.rate(Requests)(Filter.All()), Series.of(Signal.mean(Latency)(Filter.All()))()))
    val wide  = throughput.copy(title = "wide", width = 25)
    val badQ  = Widget.TimeSeries("q", List(Series.of(Signal.quantile(Latency)(1.5, Filter.All()))()))
    val badT  = p99.copy(title = "badT", thresholds = List(Threshold.percent(Percent(5))))
    val err   = dash(Row("r", List(mixed, wide, badQ, badT))).left.toOption.get
    assert(err.contains("widget 'mixed': series have different units: PerSecond, Measured(Some(s))"), err)
    assert(err.contains("widget 'wide': width must be in 1..24, got 25"), err)
    assert(err.contains("widget 'q': quantile must be in (0, 1), got 1.5"), err)
    assert(err.contains("widget 'badT': threshold 0.05 is in Fraction, but the series are in Measured(Some(s))"), err)

  test("dashboard-level checks"):
    val foreign = Variable(EnvKey)
    val err = Dashboard.from(
      "bad uid!", "", List(Row("r", Nil, repeat = Some(foreign))), variables = vars :+ Variable(EnvKey),
      refresh = Some(100.millis)
    ).left.toOption.get
    assert(err.startsWith("dashboard 'bad uid!': "), err)
    List(
      "uid must be at most 40 of [a-zA-Z0-9_-]",
      "title must not be empty",
      "refresh must be at least 1s",
      "each label key can only have one variable",
      "row 'r' repeats env, which is not a dashboard variable"
    ).foreach(e => assert(err.contains(e), s"missing '$e' in: $err"))

  test("thresholds are converted with the metric's kind: squants and coulomb"):
    assertEquals(Threshold.of(Latency)(Milliseconds(500)).value, 0.5)
    assertEquals(Threshold.of(CoulombLatency)(0.25.withUnit[Second]).value, 0.25)
    assertEquals(Threshold.of(Latency)(Milliseconds(500)).unit, Some(ValueUnit.Measured(Some("s"))))

  test("forAlert plots the alert's signal over its window with its thresholds"):
    val w = Widget.forAlert(FailureRate.alert)
    assertEquals(w.series.map(_.window), List(Window.Fixed(15.minutes)))
    assertEquals(w.series.head.unit, ValueUnit.Fraction)
    assertEquals(w.thresholds.map(t => t.severity -> t.value), List(Severity.Warning -> 0.02, Severity.Critical -> 0.05))

  test("series only group by, and filter on, labels of their own metric"):
    assertNoDiff(compileErrors("Series.rate(Requests)(Filter.All(), Requests.route)"), "")
    assert(compileErrors("Series.rate(Requests)(Filter.All(), Latency.route)").nonEmpty)
    assert(compileErrors("Series.rate(Requests)(Latency.route === Route.Home)").nonEmpty)
    assert(compileErrors("Series.of(Signal.mean(Latency)(Filter.All()))(Requests.route)").nonEmpty)
    assert(compileErrors("Widget.heatmap(Latency)(\"h\", Requests.route === Route.Home)").nonEmpty)
    assert(compileErrors("Threshold.of(Latency)(5L)").nonEmpty)

  test("level series: plotted in the metric's unit, as values not rates, with thresholds of that unit"):
    val s = Series.of(Signal.maxOverTime(Connections)(Filter.All()))(Connections.route)
    assertEquals(s.unit, ValueUnit.Measured(Some("{connection}")))
    assertEquals(s.perSecond, false)
    val ok  = Widget.TimeSeries("conns", List(s), thresholds = List(Threshold.of(Connections)(100L)))
    val bad = ok.copy(title = "bad", thresholds = List(Threshold.of(Latency)(Milliseconds(500))))
    assert(dash(Row("r", List(ok))).isRight)
    val err = dash(Row("r", List(bad))).left.toOption.get
    assert(err.contains("widget 'bad': threshold 0.5 is in Measured(Some(s)), but the series are in Measured(Some({connection}))"), err)
    assert(compileErrors("Series.rate(Connections)(Filter.All())").nonEmpty)
