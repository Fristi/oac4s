package oac4s.grafana.provisioner

/** What should exist in Grafana: folders and, per folder, dashboards and alert rule groups as Grafana API JSON.
  *
  *   - dashboard JSON: the dashboard model (`GrafanaDashboardRenderer.renderJson`); identified by its `uid`
  *   - rule group JSON: the provisioning API body (`GrafanaAlertRenderer.renderJson`); identified by its `title`
  */
final case class Manifest private (folders: List[FolderResources])

object Manifest:
  def from(folders: List[FolderResources]): Either[String, Manifest] =
    val dupes = folders.map(_.folder.uid).groupBy(identity).collect { case (uid, us) if us.size > 1 => uid }
    Either.cond(dupes.isEmpty, new Manifest(folders), s"duplicate folder uids: ${dupes.toList.sorted.mkString(", ")}")

  /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
  def unsafeFrom(folders: List[FolderResources]): Manifest =
    from(folders).fold(e => throw IllegalArgumentException(e), identity)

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
