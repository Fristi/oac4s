package oac4s.grafana.besom

import io.circe.Json
import io.circe.parser.parse
import oac4s.alerts.*
import oac4s.alerts.grafana.*
import oac4s.filter.*
import scala.concurrent.duration.*

class BesomAlertRendererSuite extends munit.FunSuite:
  private val ds     = GrafanaDatasource.Prometheus("prom")
  private val besom  = BesomAlertRenderer.unsafeFrom(ds, interval = 30.seconds)
  private val sdk    = GrafanaAlertRenderer.unsafeFrom(ds, folderUid = "oac4s", interval = 30.seconds)

  private def json(s: String): Json = parse(s).fold(throw _, identity)

  /** Grouped and notifying no data, so the group has a no-data companion rule. */
  private val noData = Alert.Count.unsafeFrom(
    id = "invoice-webhook-results",
    description = "results per handler",
    signal = Signal.count(WebhookHandlerResult)(WebhookHandlerResult.outcome === Outcome.Failed),
    window = 5.minutes,
    critical = 1,
    pendingFor = Some(1.minute),
    groupBy = List(WebhookHandlerResult.handler),
    onMissingData = OnMissingData.NotifyNoData
  )

  private val alerts = BillingAlerts.all ++ LatencyAlerts.all :+ noData

  /** The SDK rule's JSON, in the provisioning API's field names, from a Besom rule. */
  private def asApiJson(r: Rule): Json =
    Json.obj(
      "title"        -> Json.fromString(r.name),
      "uid"          -> Json.fromString(r.uid),
      "condition"    -> Json.fromString(r.condition),
      "for"          -> Json.fromString(r.`for`),
      "labels"       -> Json.fromFields(r.labels.view.mapValues(Json.fromString)),
      "annotations"  -> Json.fromFields(r.annotations.view.mapValues(Json.fromString)),
      "noDataState"  -> Json.fromString(r.noDataState),
      "execErrState" -> Json.fromString(r.execErrState),
      "data" -> Json.arr(r.data.map(q =>
        Json.obj(
          "refId"             -> Json.fromString(q.refId),
          "datasourceUid"     -> Json.fromString(q.datasourceUid),
          "relativeTimeRange" -> Json.obj("from" -> Json.fromInt(q.from), "to" -> Json.fromInt(q.to)),
          "model"             -> json(q.model)
        )
      )*)
    ).deepMerge(Json.fromFields(r.missingSeriesEvalsToResolve.map(n => "missingSeriesEvalsToResolve" -> Json.fromInt(n))))

  private val compared = Set("title", "uid", "condition", "for", "labels", "annotations", "noDataState", "execErrState", "data", "missingSeriesEvalsToResolve")

  test("rules carry exactly what GrafanaAlertRenderer renders"):
    val group    = besom.render("billing", alerts)
    val expected = json(sdk.renderJson("billing", alerts)).hcursor.downField("rules").as[List[Json]].fold(throw _, identity)
    assertEquals(group.rules.size, expected.size)
    group.rules.zip(expected).foreach { (r, e) =>
      val subset = e.asObject.get.filterKeys(compared).toJson
      assertEquals(asApiJson(r), subset, r.name)
    }

  test("group name and interval"):
    val group = besom.render("billing", alerts)
    assertEquals((group.name, group.intervalSeconds), ("billing", 30))

  test("the no-data companion rule is included"):
    assertEquals(besom.rules(noData).map(_.name), List("invoice-webhook-results critical", "invoice-webhook-results no data"))

  test("interval must be whole seconds"):
    assert(BesomAlertRenderer.from(ds, interval = 1500.millis).isLeft)
