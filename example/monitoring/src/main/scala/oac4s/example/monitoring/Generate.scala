package oac4s.example.monitoring

import oac4s.alerts.grafana.GrafanaAlertRenderer
import oac4s.blocks.catseffect.alerts.CatsEffectAlerts
import oac4s.blocks.catseffect.dashboard.{CatsEffectDashboard, CatsEffectDashboardConfig}
import oac4s.blocks.jvm.alerts.JvmAlerts
import oac4s.blocks.jvm.dashboard.{JvmDashboard, JvmDashboardConfig}
import oac4s.blocks.keypool.alerts.KeypoolAlerts
import oac4s.blocks.keypool.dashboard.{KeypoolDashboard, KeypoolDashboardConfig}
import oac4s.dashboards.grafana.GrafanaDashboardRenderer
import oac4s.grafana.GrafanaDatasource
import oac4s.grafana.provisioner.{Folder, FolderResources, LockDir, Manifest}
import java.nio.file.Path
import scala.concurrent.duration.*

/** Everything the example provisions into Grafana. */
object ExampleGrafana:
  /** The Prometheus data source grafana/otel-lgtm provisions. */
  val datasource       = GrafanaDatasource.Prometheus("prometheus")
  val folder           = Folder("oac4s-example", "oac4s example")
  val jvmFolder        = Folder("oac4s-example-jvm", "oac4s example JVM")
  val keypoolFolder    = Folder("oac4s-example-keypool", "oac4s example keypool")
  val catsEffectFolder = Folder("oac4s-example-cats-effect", "oac4s example Cats Effect")
  val lockDir          = Path.of("example/grafana/generated")

  // Grafana evaluates on a 10s base tick; group intervals must be a multiple of it.
  private val alerts           = GrafanaAlertRenderer.unsafeFrom(datasource, folderUid = folder.uid, interval = 10.seconds)
  private val jvmRules         = GrafanaAlertRenderer.unsafeFrom(datasource, folderUid = jvmFolder.uid, interval = 1.minute)
  private val keypoolRules     = GrafanaAlertRenderer.unsafeFrom(datasource, folderUid = keypoolFolder.uid, interval = 1.minute)
  private val catsEffectRules  = GrafanaAlertRenderer.unsafeFrom(datasource, folderUid = catsEffectFolder.uid, interval = 1.minute)
  private val dashboards       = GrafanaDashboardRenderer(datasource)
  private val jvmAlerts        = JvmAlerts.unsafeFrom()
  private val keypoolAlerts    = KeypoolAlerts.unsafeFrom()
  private val catsEffectAlerts = CatsEffectAlerts.unsafeFrom()

  val manifest: Manifest = Manifest.unsafeFrom(List(
    FolderResources(
      folder,
      dashboards = List(dashboards.renderJson(ExampleDashboard.dashboard)),
      ruleGroups = List(alerts.renderJson("example", ExampleAlerts.all))
    ),
    // The JVM blocks with their defaults: the server exports runtime metrics through runtime-telemetry.
    FolderResources(
      jvmFolder,
      dashboards = List(dashboards.renderJson(JvmDashboard.unsafeFrom(JvmDashboardConfig(alerts = jvmAlerts.all)))),
      ruleGroups = List(jvmRules.renderJson("jvm", jvmAlerts.all))
    ),
    // The keypool blocks with their defaults: the server's open-meteo client pool exports keypool-otel4s metrics.
    FolderResources(
      keypoolFolder,
      dashboards = List(dashboards.renderJson(KeypoolDashboard.unsafeFrom(KeypoolDashboardConfig(alerts = keypoolAlerts.all)))),
      ruleGroups = List(keypoolRules.renderJson("keypool", keypoolAlerts.all))
    ),
    // The Cats Effect blocks with their defaults: the server exports IORuntimeMetrics of its runtime.
    FolderResources(
      catsEffectFolder,
      dashboards = List(dashboards.renderJson(CatsEffectDashboard.unsafeFrom(CatsEffectDashboardConfig(alerts = catsEffectAlerts.all)))),
      ruleGroups = List(catsEffectRules.renderJson("cats-effect", catsEffectAlerts.all))
    )
  ))

/** `sbt grafanaGenerate`: renders [[ExampleGrafana.manifest]] into the committed lock dir. */
@main def generate(): Unit =
  LockDir.write(ExampleGrafana.lockDir, ExampleGrafana.manifest).foreach(p => println(s"wrote $p"))
