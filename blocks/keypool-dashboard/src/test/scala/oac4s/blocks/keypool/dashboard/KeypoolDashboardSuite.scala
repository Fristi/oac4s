package oac4s.blocks.keypool.dashboard

import io.circe.Json
import io.circe.parser.parse
import oac4s.{CounterDef, ValueKind}
import oac4s.alerts.{Alert, Signal}
import oac4s.blocks.keypool.metrics.*
import oac4s.dashboards.Widget
import oac4s.dashboards.grafana.GrafanaDashboardRenderer
import oac4s.filter.Filter
import oac4s.grafana.GrafanaDatasource
import scala.concurrent.duration.*

class KeypoolDashboardSuite extends munit.FunSuite:
  private val renderer = GrafanaDashboardRenderer(GrafanaDatasource.Prometheus("prom"))

  private def json(config: KeypoolDashboardConfig): Json =
    parse(renderer.renderJson(KeypoolDashboard.unsafeFrom(config))).fold(throw _, identity)

  private def exprs(j: Json): List[String] =
    def go(ps: List[Json]): List[String] = ps.flatMap { p =>
      val c = p.hcursor
      c.downField("targets").values.toList.flatten.flatMap(_.hcursor.get[String]("expr").toOption) ++ go(c.downField("panels").values.toList.flatten)
    }
    go(j.hcursor.downField("panels").values.toList.flatten)

  test("defaults: every row, job, instance and pool variables"):
    val d = KeypoolDashboard.unsafeFrom()
    assertEquals(d.uid, "keypool")
    assertEquals(d.rows.map(_.title), List("Overview", "Resources", "Acquire", "Usage", "Destroyed"))
    assertEquals(d.variables.map(_.name), List("job", "instance", "pool_name"))

  test("renders Prometheus queries on the keypool names, filtered by the variables"):
    val es  = exprs(json(KeypoolDashboardConfig()))
    val all = es.mkString("\n")
    assert(es.exists(_.contains("""keypool_resource_count{keypool_resource_state="idle",job=~"$job",instance=~"$instance",pool_name=~"$pool_name"}""")), all)
    assert(es.exists(_.contains("keypool_acquire_duration_seconds_bucket")), all)
    assert(es.exists(_.contains("keypool_resource_use_duration_seconds_count")), all)
    assert(es.exists(_.contains("keypool_resource_destroyed_total")), all)
    assert(es.exists(_.contains("sum by (keypool_destroy_reason) ")), all)

  test("rows can be picked and alerts shown, opting out of variables their metrics don't declare"):
    object Requests extends CounterDef[Long]("requests", ValueKind.LongKind)
    val other = Alert.Count.unsafeFrom("requests", "Requests", Signal.count(Requests)(Filter.All()), 5.minutes, critical = 1)
    val d     = KeypoolDashboard.unsafeFrom(KeypoolDashboardConfig(rows = List(KeypoolRow.Acquire), alerts = List(other)))
    assertEquals(d.rows.map(_.title), List("Acquire", "Alerts"))
    val w = d.rows.last.widgets.head.asInstanceOf[Widget.TimeSeries]
    assertEquals(w.ignoreVariables, Set[oac4s.LabelKey[?]](KeypoolAttributes.Job, KeypoolAttributes.Instance, KeypoolAttributes.PoolName))

  test("invalid configuration is reported"):
    assert(KeypoolDashboard.from(KeypoolDashboardConfig(uid = "")).isLeft)
    val foreign = KeypoolDashboard.from(KeypoolDashboardConfig(variables = List(KeypoolAttributes.DestroyReason)))
    assert(foreign.isLeft, foreign)
