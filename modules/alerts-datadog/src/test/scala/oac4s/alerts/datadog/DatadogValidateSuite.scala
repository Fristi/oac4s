package oac4s.alerts.datadog

import com.datadog.api.client.ApiClient
import com.datadog.api.client.v1.api.MonitorsApi
import scala.jdk.CollectionConverters.*

/** Checks rendered monitors with Datadog's `POST /api/v1/monitor/validate`, which creates nothing. Runs only with
  * `DD_API_KEY` and `DD_APP_KEY` set (and `DD_SITE` for non-US1 sites).
  */
class DatadogValidateSuite extends munit.FunSuite:
  private val keys = for
    api <- sys.env.get("DD_API_KEY")
    app <- sys.env.get("DD_APP_KEY")
  yield (api, app)

  test("Datadog accepts every rendered monitor"):
    assume(keys.isDefined, "DD_API_KEY / DD_APP_KEY not set")
    val client = ApiClient.getDefaultApiClient
    client.configureApiKeys(Map("apiKeyAuth" -> keys.get._1, "appKeyAuth" -> keys.get._2).asJava)
    sys.env.get("DD_SITE").foreach(site => client.setServerVariables(Map("site" -> site).asJava))
    val api      = MonitorsApi(client)
    val rendered = DatadogMonitorRenderer().render("oac4s-validate", Fixtures.all ++ Fixtures.exprs).fold(e => fail(e.mkString), identity)
    val monitors = rendered.flatMap(a => a.signal :: a.gate.toList)
    monitors.foreach(m => api.validateMonitor(m))
