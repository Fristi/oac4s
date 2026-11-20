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
  private val renderer = GrafanaAlertRenderer.unsafeFrom(ds, folderUid = "oac4s", interval = 30.seconds)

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
    val errors = compileErrors("""GrafanaAlertRenderer.unsafeFrom(ds: GrafanaDatasource, folderUid = "f")""")
    assert(errors.contains("SignalQuery"), errors)
    assert(compileErrors("""new GrafanaDatasource { def uid = "x"; def pluginType = "postgres" }""").nonEmpty)
    assertEquals(compileErrors("""GrafanaAlertRenderer.unsafeFrom(GrafanaDatasource.Prometheus("p"), folderUid = "f")"""), "")

  test("interval must be whole seconds"):
    assert(GrafanaAlertRenderer.from(ds, "f", interval = 1500.millis).left.exists(_.contains("whole seconds")))
    intercept[IllegalArgumentException](GrafanaAlertRenderer.unsafeFrom(ds, "f", interval = 1500.millis))

  private val byHandler = Alert.Ratio.unsafeFrom(
    "rate-by-handler", "failure rate per handler",
    Signal.ratio(WebhookHandlerResult)(base = Filter.All(), subset = WebhookHandlerResult.outcome === Outcome.Failed), 5.minutes,
    critical = Percent(5), groupBy = List(WebhookHandlerResult.handler), onMissingData = OnMissingData.NotifyNoData
  )
  private val groups =
    """(label_replace(vector(1), "handler", "InvoiceEventHandler", "", "") or label_replace(vector(1), "handler", "RefundEventHandler", "", ""))"""

  test("groupBy: aggregated and gated per group"):
    assertEquals(
      PromQLSignal.query(byHandler),
      s"""((sum by (handler) (increase($m{outcome="failed"}[5m])) or sum by (handler) (increase($m[5m])) * 0) / """ +
        s"""sum by (handler) (increase($m[5m]))) and on(handler) (sum by (handler) (increase($m[5m])) > 0)"""
    )

  test("grouped counts under Default are zero for every expected group"):
    val a = Alert.Count.unsafeFrom(
      "silent", "no calls", Signal.count(WebhookHandlerResult)(Filter.All()), 5.minutes,
      critical = 1, comparator = Comparator.Below, groupBy = List(WebhookHandlerResult.handler)
    )
    assertEquals(PromQLSignal.query(a), s"""(sum by (handler) (increase($m[5m])) or ($groups * 0))""")
    val rule = json(renderer.rules(a).head.toJSON).hcursor
    assertEquals(rule.downField("noDataState").as[String], Right("OK"))
    assertEquals(rule.downField("missingSeriesEvalsToResolve").focus, None)

  test("max: some observation above the bound, compared with 0"):
    val a = Alert.Measure.unsafeFrom("slowest", "slowest call", Signal.max(WebhookHandlerDuration)(Filter.All()), 5.minutes, critical = 1.0)
    val q = PromQLSignal.query(a, 1.0)
    assertEquals(
      q.expr,
      s"""(sum(increase(${d}_count[5m])) - sum(increase(${d}_bucket{le="1"}[5m]))) and on() (sum(increase(${d}_count[5m])) > 0)"""
    )
    assertEquals(q.threshold, 0.0)
    val ev = json(renderer.rules(a).head.toJSON).hcursor.downField("data").downN(1).downField("model").downField("conditions").downN(0).downField("evaluator")
    assertEquals(ev.downField("params").as[List[Double]], Right(List(0.0)))
    assertEquals(json(renderer.rules(a).head.toJSON).hcursor.downField("annotations").downField("threshold").as[String], Right("1.0 s"))

  test("NotifyNoData: missing series resolve, and a companion rule fires per group without data"):
    val rules = renderer.rules(byHandler).map(r => json(r.toJSON).hcursor)
    assertEquals(rules.map(_.downField("title").as[String].toOption.get), List("rate-by-handler critical", "rate-by-handler no data"))
    assertEquals(rules.head.downField("missingSeriesEvalsToResolve").as[Long], Right(1L))
    val nd = rules(1)
    assertEquals(
      nd.downField("data").downN(0).downField("model").downField("expr").as[String],
      Right(s"""$groups unless on(handler) (sum by (handler) (increase($m[5m])) > 0)""")
    )
    assertEquals(nd.downField("labels").as[Map[String, String]].map(_.removed("alert_id")), Right(Map("severity" -> "critical", "oac4s_state" -> "nodata")))
    val show = renderer.rules(Alert.Ratio.unsafeFrom(
      "show", "x", byHandler.signal, 5.minutes, critical = Percent(5), groupBy = byHandler.groupBy, onMissingData = OnMissingData.ShowNoData
    )).last
    assertEquals(show.labels.get("oac4s_notify"), "false")

  test("Default on other signals keeps the last state; Resolve resolves on the next evaluation"):
    def rule(o: OnMissingData) = json(renderer.rules(Alert.Ratio.unsafeFrom(
      s"r-$o", "x", byHandler.signal, 5.minutes, critical = Percent(5), groupBy = byHandler.groupBy, onMissingData = o
    )).head.toJSON).hcursor
    assertEquals(rule(OnMissingData.Default).downField("noDataState").as[String], Right("KeepLast"))
    assertEquals(rule(OnMissingData.Default).downField("missingSeriesEvalsToResolve").as[Long], Right(60480L))
    assertEquals(rule(OnMissingData.Resolve).downField("noDataState").as[String], Right("OK"))
    assertEquals(rule(OnMissingData.Resolve).downField("missingSeriesEvalsToResolve").as[Long], Right(1L))
    assertEquals(renderer.rules(Alert.Ratio.unsafeFrom("r", "x", byHandler.signal, 5.minutes, critical = Percent(5), groupBy = byHandler.groupBy)).size, 1)

  test("level: statistic over the window, gated on series with a value; thresholds carry the unit"):
    object Backlog extends oac4s.GaugeDef[Double]("billing.backlog", oac4s.ValueKind.DoubleKind.withUnit("s")):
      val handler = label[Handler]("handler")
    val a = Alert.Level.unsafeFrom(
      "backlog", "backlog too old", Signal.maxOverTime(Backlog)(Filter.All()), 5.minutes,
      critical = 60.0, groupBy = List(Backlog.handler), onMissingData = OnMissingData.NotifyNoData
    )
    val b = "billing_backlog_seconds"
    val present = s"count by (handler) (last_over_time($b[5m])) > 0"
    assertEquals(PromQLSignal.query(a), s"max by (handler) (max_over_time($b[5m])) and on(handler) ($present)")
    val rules = renderer.rules(a).map(r => json(r.toJSON).hcursor)
    assertEquals(rules.head.downField("annotations").downField("threshold").as[String], Right("60.0 s"))
    assertEquals(
      rules(1).downField("data").downN(0).downField("model").downField("expr").as[String].map(_.endsWith(s"unless on(handler) ($present)")),
      Right(true)
    )
