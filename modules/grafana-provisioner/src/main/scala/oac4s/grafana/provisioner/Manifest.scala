package oac4s.grafana.provisioner

/** What should exist in Grafana: folders and, per folder, dashboards and alert rule groups as Grafana API JSON.
  *
  *   - dashboard JSON: the dashboard model (`GrafanaDashboardRenderer.renderJson`); identified by its `uid`
  *   - rule group JSON: the provisioning API body (`GrafanaAlertRenderer.renderJson`); identified by its `title`
  */
final case class Manifest(folders: List[FolderResources]):
  require(folders.map(_.folder.uid).distinct.size == folders.size, "duplicate folder uids")

final case class Folder(uid: String, title: String)

final case class FolderResources(folder: Folder, dashboards: List[String] = Nil, ruleGroups: List[String] = Nil):
  /** `(uid, json)` per dashboard. */
  def dashboardsByUid: List[(String, String)] =
    dashboards.map(j => required(j, "uid", "dashboard") -> j)

  /** `(group, json)` per rule group. */
  def ruleGroupsByName: List[(String, String)] =
    ruleGroups.map(j => required(j, "title", "rule group") -> j)

  private def required(json: String, field: String, what: String): String =
    Json.text(Json.parse(json), field).getOrElse(throw IllegalArgumentException(s"$what without '$field' in folder ${folder.uid}"))
