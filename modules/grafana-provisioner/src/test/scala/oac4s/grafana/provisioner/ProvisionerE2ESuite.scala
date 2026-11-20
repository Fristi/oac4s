package oac4s.grafana.provisioner

import munit.FunSuite
import oac4s.alerts.grafana.{BillingAlerts, GrafanaAlertRenderer, LatencyAlerts}
import oac4s.dashboards.grafana.{GrafanaDashboardRenderer, HttpDashboard}
import oac4s.grafana.GrafanaDatasource
import org.testcontainers.DockerClientFactory
import org.testcontainers.grafana.LgtmStackContainer
import scala.concurrent.duration.*

/** Plan/apply against a real `grafana/otel-lgtm`: apply converges, edits are updates, prune deletes. Needs Docker. */
class ProvisionerE2ESuite extends FunSuite:
  override val munitTimeout: Duration = 5.minutes

  private val ds         = GrafanaDatasource.Prometheus("prometheus")
  private val folder     = Folder("oac4s-e2e", "oac4s e2e")
  private val alerts     = GrafanaAlertRenderer.unsafeFrom(ds, folderUid = folder.uid, interval = 10.seconds)
  private val dashboards = GrafanaDashboardRenderer(ds)

  private def manifest(groups: List[String]) = Manifest.unsafeFrom(List(FolderResources(
    folder,
    dashboards = List(dashboards.renderJson(HttpDashboard.dashboard)),
    ruleGroups = groups
  )))

  private val billing = alerts.renderJson("billing", BillingAlerts.all)
  private val latency = alerts.renderJson("latency", LatencyAlerts.all)

  private def dockerAvailable =
    try DockerClientFactory.instance().isDockerAvailable
    catch case _: Throwable => false

  private def actions(cs: List[Change]) = cs.map(c => c.action -> c.resource)

  test("apply converges, detects updates and prunes"):
    assume(dockerAvailable, "Docker not available")
    val c = LgtmStackContainer("grafana/otel-lgtm:0.40.0")
    c.withStartupTimeout(java.time.Duration.ofMinutes(3))
    c.start()
    try
      val client = GrafanaClient(c.getGrafanaHttpUrl, GrafanaAuth.Basic("admin", "admin"))
      val opts   = ProvisionOptions(prune = true)

      val first = Provisioner.plan(manifest(List(billing, latency)), client, opts)
      assert(first.forall(_.action == Action.Create), first.mkString("\n"))
      Provisioner.apply(first, client, opts)

      val again = Provisioner.plan(manifest(List(billing, latency)), client, opts)
      assert(again.forall(_.action == Action.Unchanged), again.mkString("\n"))

      val edited  = alerts.renderJson("billing", BillingAlerts.all.take(1))
      val changed = Provisioner.plan(manifest(List(edited)), client, opts)
      assertEquals(
        actions(changed.filter(_.action != Action.Unchanged)),
        List(Action.Update -> Resource.RuleGroup(folder.uid, "billing"), Action.Delete -> Resource.RuleGroup(folder.uid, "latency"))
      )
      Provisioner.apply(changed, client, opts)
      assert(client.ruleGroup(folder.uid, "latency").isEmpty)
      assertEquals(client.ruleGroup(folder.uid, "billing").map(g => Json.elements(g.get("rules")).size), Some(BillingAlerts.all.head.thresholds.size))

      val settled = Provisioner.plan(manifest(List(edited)), client, opts)
      assert(settled.forall(_.action == Action.Unchanged), settled.mkString("\n"))
    finally c.stop()
