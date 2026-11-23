package oac4s.blocks.catseffect.dashboard

import io.circe.Json
import io.circe.parser.parse
import oac4s.{CounterDef, ValueKind}
import oac4s.alerts.{Alert, Signal}
import oac4s.blocks.catseffect.metrics.*
import oac4s.dashboards.Widget
import oac4s.dashboards.grafana.GrafanaDashboardRenderer
import oac4s.filter.Filter
import oac4s.grafana.GrafanaDatasource
import scala.concurrent.duration.*

class CatsEffectDashboardSuite extends munit.FunSuite:
  private val renderer = GrafanaDashboardRenderer(GrafanaDatasource.Prometheus("prom"))

  private def json(config: CatsEffectDashboardConfig): Json =
    parse(renderer.renderJson(CatsEffectDashboard.unsafeFrom(config))).fold(throw _, identity)

  private def exprs(j: Json): List[String] =
    def go(ps: List[Json]): List[String] = ps.flatMap { p =>
      val c = p.hcursor
      c.downField("targets").values.toList.flatten.flatMap(_.hcursor.get[String]("expr").toOption) ++ go(c.downField("panels").values.toList.flatten)
    }
    go(j.hcursor.downField("panels").values.toList.flatten)

  test("defaults: every row, job, instance and pool variables"):
    val d = CatsEffectDashboard.unsafeFrom()
    assertEquals(d.uid, "cats-effect")
    assertEquals(
      d.rows.map(_.title),
      List("Overview", "CPU starvation", "Compute pool", "Worker threads", "Local queues", "Timer heaps", "Pollers")
    )
    assertEquals(d.variables.map(_.name), List("job", "instance", "pool_id"))

  test("renders Prometheus queries on the otel4s names, filtered by the variables the metric declares"):
    val es  = exprs(json(CatsEffectDashboardConfig()))
    val all = es.mkString("\n")
    assert(es.exists(_.contains("""cats_effect_runtime_cpu_starvation_clock_drift_current_milliseconds{job=~"$job",instance=~"$instance"}""")), all)
    assert(es.exists(_.contains("cats_effect_runtime_cpu_starvation_count_total")), all)
    assert(es.exists(_.contains("""cats_effect_runtime_wstp_compute_thread_active_count{job=~"$job",instance=~"$instance",pool_id=~"$pool_id"}""")), all)
    assert(es.exists(_.contains("cats_effect_runtime_wstp_worker_thread_idle_duration_nanoseconds_total")), all)
    assert(es.exists(_.contains("cats_effect_runtime_wstp_worker_localqueue_fiber_stolen_count_total")), all)
    assert(es.exists(_.contains("cats_effect_runtime_wstp_worker_timerheap_next_due_nanoseconds")), all)
    assert(es.exists(_.contains("sum by (poller_operation, poller_operation_status) ")), all)
    assert(!es.exists(e => e.contains("cpu_starvation") && e.contains("pool_id")), all)

  test("a worker variable filters the per worker metrics only"):
    val config = CatsEffectDashboardConfig(variables = List(CatsEffectAttributes.Job, CatsEffectAttributes.WorkerIndex))
    val es     = exprs(json(config))
    assert(es.exists(e => e.contains("localqueue_fiber_count_total") && e.contains("""worker_index=~"$worker_index"""")), es.mkString("\n"))
    assert(es.filter(_.contains("compute_thread")).forall(!_.contains("worker_index")), es.mkString("\n"))

  test("rows can be picked and alerts shown, opting out of variables their metrics don't declare"):
    object Requests extends CounterDef[Long]("requests", ValueKind.LongKind)
    val other = Alert.Count.unsafeFrom("requests", "Requests", Signal.count(Requests)(Filter.All()), 5.minutes, critical = 1)
    val d     = CatsEffectDashboard.unsafeFrom(CatsEffectDashboardConfig(rows = List(CatsEffectRow.Compute), alerts = List(other)))
    assertEquals(d.rows.map(_.title), List("Compute pool", "Alerts"))
    val w = d.rows.last.widgets.head.asInstanceOf[Widget.TimeSeries]
    assertEquals(w.ignoreVariables, Set[oac4s.LabelKey[?]](CatsEffectAttributes.Job, CatsEffectAttributes.Instance, CatsEffectAttributes.PoolId))

  test("invalid configuration is reported"):
    assert(CatsEffectDashboard.from(CatsEffectDashboardConfig(uid = "")).isLeft)
    val Foreign: oac4s.LabelKey[String] = oac4s.LabelKey("foreign")
    val foreign = CatsEffectDashboard.from(CatsEffectDashboardConfig(variables = List(Foreign)))
    assert(foreign.left.exists(_.contains("no Cats Effect metric declares variable foreign")), foreign)
