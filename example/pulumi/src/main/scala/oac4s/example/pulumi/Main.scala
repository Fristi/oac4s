package oac4s.example.pulumi

import besom.*
import oac4s.blocks.catseffect.dashboard.{CatsEffectDashboard, CatsEffectDashboardConfig}
import oac4s.blocks.jvm.dashboard.{JvmDashboard, JvmDashboardConfig}
import oac4s.blocks.keypool.dashboard.{KeypoolDashboard, KeypoolDashboardConfig}
import oac4s.dashboards.grafana.GrafanaDashboardRenderer
import oac4s.example.monitoring.{ExampleAlerts, ExampleDashboard, ExampleGrafana as G}
import oac4s.grafana.besom.*
import scala.concurrent.duration.*

/** The same folders, dashboards and alerts as `ExampleGrafana.manifest`, as Pulumi resources. Dashboard and rule
  * uids are global in Grafana, so use either this or `sbt grafanaApply` on one Grafana, not both.
  */
object ExampleStack:
  private def folder(f: oac4s.grafana.provisioner.Folder) = Folder(f.uid, f.title)

  private val dashboards = GrafanaDashboardRenderer(G.datasource)
  private def dashboard(json: String) = Dashboard.unsafeFrom(json)

  // Grafana evaluates on a 10s base tick; group intervals must be a multiple of it.
  private val alerts = BesomAlertRenderer.unsafeFrom(G.datasource, interval = 10.seconds)
  private val blocks = BesomAlertRenderer.unsafeFrom(G.datasource, interval = 1.minute)

  val manifest: Manifest = Manifest.unsafeFrom(List(
    FolderResources(
      folder(G.folder),
      List(dashboard(dashboards.renderJson(ExampleDashboard.dashboard))),
      List(alerts.render("example", ExampleAlerts.all))
    ),
    FolderResources(
      folder(G.jvmFolder),
      List(dashboard(dashboards.renderJson(JvmDashboard.unsafeFrom(JvmDashboardConfig(alerts = G.jvmAlerts.all))))),
      List(blocks.render("jvm", G.jvmAlerts.all))
    ),
    FolderResources(
      folder(G.keypoolFolder),
      List(dashboard(dashboards.renderJson(KeypoolDashboard.unsafeFrom(KeypoolDashboardConfig(alerts = G.keypoolAlerts.all))))),
      List(blocks.render("keypool", G.keypoolAlerts.all))
    ),
    FolderResources(
      folder(G.catsEffectFolder),
      List(dashboard(dashboards.renderJson(CatsEffectDashboard.unsafeFrom(CatsEffectDashboardConfig(alerts = G.catsEffectAlerts.all))))),
      List(blocks.render("cats-effect", G.catsEffectAlerts.all))
    )
  ))

/** `pulumi up` in example/pulumi, see its README. Grafana url and login come from the stack config.
  *
  * With `telegramChatId` and (secret) `telegramBotToken` set, every alert is also sent to that Telegram chat.
  */
@main def main(): Unit = Pulumi.run {
  val provisioned = GrafanaBesom.provision(ExampleStack.manifest)
  val telegram = config.getString("telegramChatId").flatMap {
    case None => Output(None)
    case Some(chatId) =>
      val bot = Integration.Telegram(botToken = config.requireString("telegramBotToken"), chatId = chatId)
      GrafanaBesom.notifications(Notifications.unsafeFrom(ContactPoint("telegram", List(bot)))).map(Some(_))
  }
  Stack(provisioned, telegram).exports(
    dashboards = provisioned.flatMap(_.dashboards.map(_.url).sequence),
    telegram = telegram.map(_.isDefined)
  )
}
