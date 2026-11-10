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
