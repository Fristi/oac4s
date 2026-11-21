package oac4s.promql

import oac4s.{CounterDef, LabelCodec, StringValued, ValueKind}
import oac4s.filter.*
import scala.concurrent.duration.*

enum Odd(val labelValue: String) extends StringValued derives LabelCodec:
  case Quoted extends Odd("a\"b\\c")
  case Dotted extends Odd("a.b")
  case Plain  extends Odd("c")

enum Outcome(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok     extends Outcome("ok")
  case Failed extends Outcome("failed")

object Weird extends CounterDef[Long]("weird", ValueKind.LongKind):
  val odd     = label[Odd]("odd")
  val outcome = label[Outcome]("outcome")

object HandlerResult extends CounterDef[Long]("billing_service.webhook_handler_result", ValueKind.LongKind)

class PromQLSuite extends munit.FunSuite:
  test("OTel names map to Prometheus counter names"):
    assertEquals(PrometheusNaming.counterName(HandlerResult), "billing_service_webhook_handler_result_total")
    object Latency extends CounterDef[Double]("http.server.time", ValueKind.DoubleKind, unit = Some("ms"))
    assertEquals(PrometheusNaming.counterName(Latency), "http_server_time_milliseconds_total")
    object Reqs extends CounterDef[Long]("requests_total", ValueKind.LongKind, unit = Some("{request}"))
    assertEquals(PrometheusNaming.counterName(Reqs), "requests_total")
    object Sent extends CounterDef[Long]("net.sent", ValueKind.LongKind.withUnit("By"))
    assertEquals(PrometheusNaming.counterName(Sent), "net_sent_bytes_total")
    object SentKib extends CounterDef[Long]("net.sent", ValueKind.LongKind.withUnit("By"), unit = Some("KiBy"))
    assertEquals(PrometheusNaming.counterName(SentKib), "net_sent_kibibytes_total")

  test("label values are escaped"):
    assertEquals(PromQL.matchers(Weird.odd === Odd.Quoted), """odd="a\"b\\c"""")
    assertEquals(PromQL.matchers(Weird.odd.in(Odd.Dotted, Odd.Plain)), """odd=~"a\\.b|c"""")
    assertEquals(PromQL.matchers(Weird.outcome =!= Outcome.Ok), """outcome!="ok"""")

  test("conjunctions become comma-separated matchers, All selects everything"):
    assertEquals(PromQL.matchers(Weird.odd === Odd.Plain && Weird.outcome === Outcome.Failed), """odd="c",outcome="failed"""")
    assertEquals(PromQL.selector(Weird, Filter.All()), "weird_total")
    assertEquals(PromQL.increase(Weird, Weird.odd === Odd.Plain, 15.minutes), """sum(increase(weird_total{odd="c"}[15m]))""")

  test("durations"):
    assertEquals(PromQL.duration(15.minutes), "15m")
    assertEquals(PromQL.duration(90.seconds), "90s")
    assertEquals(PromQL.duration(2.hours), "2h")
    assertEquals(PromQL.duration(1500.millis), "1500ms")

  test("histograms: classic series names, le formatting and bucket selections"):
    object Latency
        extends oac4s.HistogramDef[Double]("http.server.duration", oac4s.Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("s"))(0.3, 1.0)):
      val outcome = label[Outcome]("outcome")
    assertEquals(PrometheusNaming.histogramName(Latency), "http_server_duration_seconds")
    assertEquals(PrometheusNaming.eventsName(Latency), "http_server_duration_seconds_count")
    assertEquals(PrometheusNaming.eventsName(Weird), "weird_total")
    assertEquals(List(0.3, 1.0, 250.0, 0.0000001).map(PrometheusNaming.leValue), List("0.3", "1", "250", "0.0000001"))
    assertEquals(
      PromQL.bucketIncrease(Latency, Latency.outcome === Outcome.Ok, 5.minutes),
      """sum by (le) (increase(http_server_duration_seconds_bucket{outcome="ok"}[5m]))"""
    )
    assertEquals(
      PromQL.bucketIncrease(Latency, Filter.All(), 1.0, 5.minutes),
      """sum(increase(http_server_duration_seconds_bucket{le="1"}[5m]))"""
    )
    assertEquals(PromQL.sumIncrease(Latency, Filter.All(), 5.minutes), "sum(increase(http_server_duration_seconds_sum[5m]))")

  test("gauges and up-down counters get no _total; dimensionless gauges get _ratio"):
    object Temp extends oac4s.GaugeDef[Double]("engine.temp", ValueKind.DoubleKind.withUnit("Cel"))
    assertEquals(PrometheusNaming.gaugeName(Temp), "engine_temp_celsius")
    object Util extends oac4s.GaugeDef[Double]("cpu.utilization", ValueKind.DoubleKind, unit = Some("1"))
    assertEquals(PrometheusNaming.gaugeName(Util), "cpu_utilization_ratio")
    object Queued extends oac4s.UpDownCounterDef[Long]("queue.items", ValueKind.LongKind, unit = Some("1"))
    assertEquals(PrometheusNaming.upDownCounterName(Queued), "queue_items")
    object Mem extends oac4s.UpDownCounterDef[Long]("mem.used", ValueKind.LongKind.withUnit("By"))
    assertEquals(PrometheusNaming.levelName(Mem), "mem_used_bytes")

class PromQLLabelNameSuite extends munit.FunSuite:
  object Pools extends CounterDef[Long]("pools", ValueKind.LongKind):
    val pool = label[String]("jvm.memory.pool.name")

  test("attribute keys map to Prometheus label names in matchers and groupings"):
    assertEquals(PrometheusNaming.labelName("jvm.memory.type"), "jvm_memory_type")
    assertEquals(PrometheusNaming.labelName("1st"), "key_1st")
    assertEquals(PromQL.matchers(Pools.pool === "G1 Eden Space"), "jvm_memory_pool_name=\"G1 Eden Space\"")
    assertEquals(
      PromQLSignal.expectedGroups(List(Map("jvm.memory.type" -> "heap"))),
      "label_replace(vector(1), \"jvm_memory_type\", \"heap\", \"\", \"\")"
    )
