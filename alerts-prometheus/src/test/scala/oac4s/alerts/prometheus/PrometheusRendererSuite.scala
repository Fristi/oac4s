package oac4s.alerts.prometheus

import oac4s.{CounterDef, LabelCodec, StringValued, ValueKind}
import oac4s.alerts.*
import io.circe.yaml.parser
import scala.concurrent.duration.*

enum Odd(val labelValue: String) extends StringValued derives LabelCodec:
  case Quoted extends Odd("a\"b\\c")
  case Dotted extends Odd("a.b")
  case Plain  extends Odd("c")

object Weird extends CounterDef[Long]("weird", ValueKind.LongKind):
  val odd = label[Odd]("odd")

class PrometheusRendererSuite extends munit.FunSuite:
  private val m = "billing_service_webhook_handler_result_total"

  test("OTel names map to Prometheus counter names"):
    assertEquals(PrometheusNaming.counterName(WebhookHandlerResult), m)
    object Latency extends CounterDef[Double]("http.server.time", ValueKind.DoubleKind, unit = Some("ms"))
    assertEquals(PrometheusNaming.counterName(Latency), "http_server_time_milliseconds_total")
    object Reqs extends CounterDef[Long]("requests_total", ValueKind.LongKind, unit = Some("{request}"))
    assertEquals(PrometheusNaming.counterName(Reqs), "requests_total")
    object Sent extends CounterDef[Long]("net.sent", ValueKind.LongKind.withUnit("By"))
    assertEquals(PrometheusNaming.counterName(Sent), "net_sent_bytes_total")
    object SentKib extends CounterDef[Long]("net.sent", ValueKind.LongKind.withUnit("By"), unit = Some("KiBy"))
    assertEquals(PrometheusNaming.counterName(SentKib), "net_sent_kibibytes_total")
    assertEquals(PrometheusNaming.alertName("invoice-webhook-failure-rate"), "invoice_webhook_failure_rate")

  test("ratio alert with cutoff"):
    val a = BillingAlerts.failureRate(Handler.InvoiceEventHandler)
    assertEquals(
      PromQL.condition(a, 0.05),
      s"""(((sum(increase($m{handler="InvoiceEventHandler",outcome="failed"}[15m])) or vector(0)) / """ +
        s"""sum(increase($m{handler="InvoiceEventHandler"}[15m]))) > 0.05) and on() """ +
        s"""(sum(increase($m{handler="InvoiceEventHandler"}[15m])) >= 20)"""
    )

  test("count alert defaults to zero"):
    val a = BillingAlerts.conversionErrors(Handler.InvoiceEventHandler)
    assertEquals(
      PromQL.condition(a, 5),
      s"""(sum(increase($m{handler="InvoiceEventHandler",outcome="failed",error_class="ConversionErrors"}[15m])) or vector(0)) > 5"""
    )

  test("label values are escaped"):
    assertEquals(PromQL.matchers(Weird.odd === Odd.Quoted), """odd="a\"b\\c"""")
    assertEquals(PromQL.matchers(Weird.odd.in(Odd.Dotted, Odd.Plain)), """odd=~"a\\.b|c"""")
    assertEquals(PromQL.matchers(WebhookHandlerResult.outcome =!= Outcome.Ok), """outcome!="ok"""")

  test("durations"):
    assertEquals(PromQL.duration(15.minutes), "15m")
    assertEquals(PromQL.duration(90.seconds), "90s")
    assertEquals(PromQL.duration(2.hours), "2h")

  test("rule file contains a rule per severity"):
    val yaml  = PrometheusRenderer.render("billing", BillingAlerts.all)
    val json  = parser.parse(yaml).fold(throw _, identity)
    val group = json.hcursor.downField("groups").downN(0)
    assertEquals(group.downField("name").as[String], Right("billing"))
    val rules = group.downField("rules").values.get.toList
    val summary = rules.map(r =>
      (r.hcursor.downField("alert").as[String].toOption.get,
       r.hcursor.downField("labels").downField("severity").as[String].toOption.get))
    assertEquals(
      summary,
      List(
        "invoice_webhook_failure_rate"      -> "warning",
        "invoice_webhook_failure_rate"      -> "critical",
        "invoice_webhook_conversion_errors" -> "critical"
      )
    )
