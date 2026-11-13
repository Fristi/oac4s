package oac4s.alerts.grafana

import io.circe.Json
import io.circe.parser.parse
import oac4s.alerts.*
import oac4s.filter.*
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

class GrafanaAlertRendererSuite extends munit.FunSuite:
  private val m        = "billing_service_webhook_handler_result_total"
  private val ds       = GrafanaDatasource.Prometheus("prom")
  private val renderer = GrafanaAlertRenderer(ds, folderUid = "oac4s", interval = 30.seconds)

  private def json(s: String): Json = parse(s).fold(throw _, identity)

  test("ratio alert with cutoff: signal in PromQL, gated on minEvents"):
    assertEquals(
      PromQLSignal.query(BillingAlerts.failureRate(Handler.InvoiceEventHandler)),
      s"""((sum(increase($m{handler="InvoiceEventHandler",outcome="failed"}[15m])) or vector(0)) / """ +
        s"""sum(increase($m{handler="InvoiceEventHandler"}[15m]))) and on() """ +
        s"""(sum(increase($m{handler="InvoiceEventHandler"}[15m])) >= 20)"""
    )


  private val d = "billing_service_webhook_handler_duration_seconds"
  private val inv = """handler="InvoiceEventHandler""""

  test("quantile: histogram_quantile over bucket increases, gated on minEvents"):
    assertEquals(
      PromQLSignal.query(LatencyAlerts.p99(Handler.InvoiceEventHandler)),
      s"""histogram_quantile(0.99, sum by (le) (increase(${d}_bucket{$inv}[5m]))) and on() """ +
        s"""(sum(increase(${d}_count{$inv}[5m])) >= 10)"""
    )

  test("fraction above: one minus the bucket's share, no data without observations"):
    assertEquals(
      PromQLSignal.query(LatencyAlerts.slow(Handler.InvoiceEventHandler)),
      s"""(1 - (sum(increase(${d}_bucket{$inv,le="0.3"}[5m])) / sum(increase(${d}_count{$inv}[5m])))) and on() """ +
        s"""(sum(increase(${d}_count{$inv}[5m])) > 0)"""
    )

  test("mean: sum over count; measure thresholds are annotated with the unit"):
    val a = LatencyAlerts.mean(Handler.InvoiceEventHandler)
    assertEquals(
      PromQLSignal.query(a),
      s"""(sum(increase(${d}_sum{$inv}[5m])) / sum(increase(${d}_count{$inv}[5m]))) and on() """ +
        s"""(sum(increase(${d}_count{$inv}[5m])) > 0)"""
    )
    val rule = json(renderer.rules(a).head.toJSON).hcursor
    assertEquals(rule.downField("annotations").downField("threshold").as[String], Right("1.0 s"))

  test("count and ratio on a histogram use its _count series"):
    val a = Alert.Count.unsafeFrom(
      "no-webhooks", "no webhooks handled", Signal.count(WebhookHandlerDuration)(Filter.All()), 10.minutes,
      critical = 1, comparator = Comparator.Below
    )
    assertEquals(PromQLSignal.query(a), s"""(sum(increase(${d}_count[10m])) or vector(0))""")

  test("count alert defaults to zero"):
    assertEquals(
      PromQLSignal.query(BillingAlerts.conversionErrors(Handler.InvoiceEventHandler)),
      s"""(sum(increase($m{handler="InvoiceEventHandler",outcome="failed",error_class="ConversionErrors"}[15m])) or vector(0))"""
    )

  test("one rule per severity, with labels, condition and states"):
    val group = renderer.render("billing", BillingAlerts.all)
    assertEquals(group.title, "billing")
    assertEquals(group.folderUid, "oac4s")
    assertEquals(group.interval, java.lang.Long.valueOf(30))
    val rules = group.rules.asScala.toList
    assertEquals(
      rules.map(r => (r.labels.get("alert_id"), r.labels.get("severity"))),
      List(
        "invoice-webhook-failure-rate"      -> "warning",
        "invoice-webhook-failure-rate"      -> "critical",
        "invoice-webhook-conversion-errors" -> "critical"
      )
    )
    assertEquals(rules.map(_.title), List(
      "invoice-webhook-failure-rate warning", "invoice-webhook-failure-rate critical", "invoice-webhook-conversion-errors critical"))
    assertEquals(rules.map(_.uid).distinct.size, 3)
    rules.foreach { r =>
      assertEquals(r.condition, "B")
      assertEquals(r.forArg, "0s")
      assertEquals(r.folderUID, "oac4s")
      assertEquals(r.ruleGroup, "billing")
      assertEquals(r.data.asScala.map(_.refId).toList, List("A", "B"))
      assertEquals(r.data.get(0).datasourceUid, "prom")
      assertEquals(r.data.get(0).relativeTimeRange.from, java.lang.Long.valueOf(900))
      assertEquals(r.data.get(1).datasourceUid, "__expr__")
    }

  test("rule JSON matches the provisioning API model"):
    val rule = json(renderer.rules(BillingAlerts.failureRate(Handler.InvoiceEventHandler)).last.toJSON).hcursor
    assertEquals(rule.downField("for").as[String], Right("0s"))
    assertEquals(rule.downField("noDataState").as[String], Right("OK"))
    assertEquals(rule.downField("execErrState").as[String], Right("Error"))
    val a = rule.downField("data").downN(0)
    assertEquals(a.downField("model").downField("expr").as[String], Right(PromQLSignal.query(BillingAlerts.failureRate(Handler.InvoiceEventHandler))))
    assertEquals(a.downField("model").downField("instant").as[Boolean], Right(true))
    assertEquals(a.downField("model").downField("datasource").downField("type").as[String], Right("prometheus"))
    val b = rule.downField("data").downN(1).downField("model")
    assertEquals(b.downField("type").as[String], Right("threshold"))
    assertEquals(b.downField("expression").as[String], Right("A"))
    assertEquals(b.downField("refId").as[String], Right("B"))
    val ev = b.downField("conditions").downN(0).downField("evaluator")
    assertEquals(ev.downField("type").as[String], Right("gt"))
    assertEquals(ev.downField("params").as[List[Double]], Right(List(0.05)))

  test("Below maps to lt and pendingFor to the rule's for"):
    val a = Alert.Count.unsafeFrom(
      "low-traffic", "too few events",
      Signal.count(WebhookHandlerResult)(Filter.All()), 10.minutes,
      critical = 3, comparator = Comparator.Below, pendingFor = Some(2.minutes), labels = Map("team" -> "billing")
    )
    val rule = json(renderer.rules(a).head.toJSON).hcursor
    assertEquals(rule.downField("for").as[String], Right("2m"))
    assertEquals(rule.downField("labels").downField("team").as[String], Right("billing"))
    val ev = rule.downField("data").downN(1).downField("model").downField("conditions").downN(0).downField("evaluator")
    assertEquals(ev.downField("type").as[String], Right("lt"))
    assertEquals(ev.downField("params").as[List[Double]], Right(List(3.0)))

  test("uids are sanitised and capped at 40 chars"):
    assertEquals(GrafanaAlertRenderer.uid("a.b c-d_e"), "a_b_c-d_e")
    val long = GrafanaAlertRenderer.uid("x" * 60 + "-critical")
    assertEquals(long.length, 40)
    assertNotEquals(long, GrafanaAlertRenderer.uid("x" * 60 + "-warning"))
    assertEquals(long, GrafanaAlertRenderer.uid("x" * 60 + "-critical"))

  test("only data sources with a query compiler are accepted"):
    val errors = compileErrors("""GrafanaAlertRenderer(ds: GrafanaDatasource, folderUid = "f")""")
    assert(errors.contains("SignalQuery"), errors)
    assert(compileErrors("""new GrafanaDatasource { def uid = "x"; def pluginType = "postgres" }""").nonEmpty)
    assertEquals(compileErrors("""GrafanaAlertRenderer(GrafanaDatasource.Prometheus("p"), folderUid = "f")"""), "")

  test("interval must be whole seconds"):
    intercept[IllegalArgumentException](GrafanaAlertRenderer(ds, "f", interval = 1500.millis))
