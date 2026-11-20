package oac4s.example.monitoring

import oac4s.alerts.grafana.GrafanaAlertRenderer
import oac4s.dashboards.grafana.GrafanaDashboardRenderer
import oac4s.grafana.GrafanaDatasource
import oac4s.grafana.provisioner.{Folder, FolderResources, LockDir, Manifest}
import java.nio.file.Path
import scala.concurrent.duration.*

/** Everything the example provisions into Grafana. */
object ExampleGrafana:
  /** The Prometheus data source grafana/otel-lgtm provisions. */
  val datasource = GrafanaDatasource.Prometheus("prometheus")
  val folder     = Folder("oac4s-example", "oac4s example")
  val lockDir    = Path.of("example/grafana/generated")

  // Grafana evaluates on a 10s base tick; group intervals must be a multiple of it.
  private val alerts     = GrafanaAlertRenderer.unsafeFrom(datasource, folderUid = folder.uid, interval = 10.seconds)
  private val dashboards = GrafanaDashboardRenderer(datasource)

  val manifest: Manifest = Manifest.unsafeFrom(List(
    FolderResources(
      folder,
      dashboards = List(dashboards.renderJson(ExampleDashboard.dashboard)),
      ruleGroups = List(alerts.renderJson("example", ExampleAlerts.all))
    )
  ))

/** `sbt grafanaGenerate`: renders [[ExampleGrafana.manifest]] into the committed lock dir. */
@main def generate(): Unit =
  LockDir.write(ExampleGrafana.lockDir, ExampleGrafana.manifest).foreach(p => println(s"wrote $p"))
