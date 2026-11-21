package oac4s.blocks.jvm.dashboard

import io.circe.Json
import io.circe.parser.parse
import oac4s.{CounterDef, ValueKind}
import oac4s.alerts.{Alert, Signal}
import oac4s.blocks.jvm.metrics.*
import oac4s.dashboards.Widget
import oac4s.dashboards.grafana.GrafanaDashboardRenderer
import oac4s.filter.Filter
import oac4s.grafana.GrafanaDatasource
import scala.concurrent.duration.*

class JvmDashboardSuite extends munit.FunSuite:
  private val renderer = GrafanaDashboardRenderer(GrafanaDatasource.Prometheus("prom"))

  private def json(config: JvmDashboardConfig): Json =
    parse(renderer.renderJson(JvmDashboard.unsafeFrom(config))).fold(throw _, identity)

  private def exprs(j: Json): List[String] =
    def go(ps: List[Json]): List[String] = ps.flatMap { p =>
      val c = p.hcursor
      c.downField("targets").values.toList.flatten.flatMap(_.hcursor.get[String]("expr").toOption) ++ go(c.downField("panels").values.toList.flatten)
    }
    go(j.hcursor.downField("panels").values.toList.flatten)

  test("defaults: every row, job and instance variables"):
    val d = JvmDashboard.unsafeFrom()
    assertEquals(d.uid, "jvm")
    assertEquals(d.rows.map(_.title), List("Overview", "Memory", "Garbage collection", "Threads", "CPU", "Classes"))
    assertEquals(d.variables.map(_.name), List("job", "instance"))

  test("renders Prometheus queries on the semconv names, filtered by the variables"):
    val j  = json(JvmDashboardConfig())
    val es = exprs(j)
    assert(es.exists(_.contains("""jvm_memory_used_bytes{jvm_memory_type="heap",job=~"$job",instance=~"$instance"}""")), es.mkString("\n"))
    assert(es.exists(_.contains("jvm_gc_duration_seconds_bucket")), es.mkString("\n"))
    assert(es.exists(_.contains("jvm_cpu_recent_utilization_ratio")), es.mkString("\n"))
    assert(es.exists(_.contains("sum by (jvm_thread_state) ")), es.mkString("\n"))
    val vars = j.hcursor.downField("templating").downField("list").values.get.toList.map(_.hcursor)
    assertEquals(vars.map(_.get[String]("type")), List(Right("query"), Right("query")))
    val instance = vars(1).get[String]("query").toOption.get
    assert(instance.startsWith("label_values({__name__=~\"jvm_memory_used_bytes|") && instance.endsWith(",job=~\"$job\"}, instance)"), instance)

  test("rows can be picked and alerts shown, opting out of variables their metrics don't declare"):
    object Requests extends CounterDef[Long]("requests", ValueKind.LongKind)
    val other = Alert.Count.unsafeFrom("requests", "Requests", Signal.count(Requests)(Filter.All()), 5.minutes, critical = 1)
    val d     = JvmDashboard.unsafeFrom(JvmDashboardConfig(rows = List(JvmRow.Memory, JvmRow.FileDescriptors), alerts = List(other)))
    assertEquals(d.rows.map(_.title), List("Memory", "File descriptors", "Alerts"))
    val w = d.rows.last.widgets.head.asInstanceOf[Widget.TimeSeries]
    assertEquals(w.ignoreVariables, Set[oac4s.LabelKey[?]](JvmAttributes.Job, JvmAttributes.Instance))

  test("invalid configuration is reported"):
    assert(JvmDashboard.from(JvmDashboardConfig(uid = "")).isLeft)
    val foreign = JvmDashboard.from(JvmDashboardConfig(variables = List(JvmAttributes.GcName)))
    assert(foreign.isLeft, foreign)
