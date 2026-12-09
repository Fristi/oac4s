package oac4s.grafana.besom

import com.grafana.relocated.jackson.databind.ObjectMapper
import scala.util.Try

/** What Pulumi should manage in Grafana: folders and, per folder, dashboards and alert rule groups.
  *
  * Like `grafana-provisioner`'s manifest, but rule groups are typed ([[BesomAlertRenderer]]) rather than JSON, since
  * the Grafana Pulumi provider takes rules as structured arguments.
  */
final case class Manifest private (folders: List[FolderResources])

object Manifest:
  /** Rejects duplicate folder uids, dashboard uids (unique across Grafana) and rule group names within a folder. */
  def from(folders: List[FolderResources]): Either[String, Manifest] =
    val groupDupes = folders.flatMap(fr => dupes(fr.ruleGroups.map(_.name)).map(g => s"${fr.folder.uid}/$g"))
    val problems = List(
      "folder uids"      -> dupes(folders.map(_.folder.uid)),
      "dashboard uids"   -> dupes(folders.flatMap(_.dashboards.map(_.uid))),
      "rule group names" -> groupDupes
    ).collect { case (what, ds) if ds.nonEmpty => s"duplicate $what: ${ds.sorted.mkString(", ")}" }
    Either.cond(problems.isEmpty, new Manifest(folders), problems.mkString("; "))

  /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
  def unsafeFrom(folders: List[FolderResources]): Manifest =
    from(folders).fold(e => throw IllegalArgumentException(e), identity)

  private def dupes(xs: List[String]): List[String] =
    xs.groupBy(identity).collect { case (x, n) if n.size > 1 => x }.toList

final case class Folder(uid: String, title: String)

final case class FolderResources(folder: Folder, dashboards: List[Dashboard] = Nil, ruleGroups: List[RuleGroup] = Nil)

/** A dashboard model as JSON (`GrafanaDashboardRenderer.renderJson`), identified by its `uid`. */
final case class Dashboard private (uid: String, json: String)

object Dashboard:
  private val mapper = ObjectMapper()

  def from(json: String): Either[String, Dashboard] =
    for
      tree <- Try(mapper.readTree(json)).toEither.left.map(e => s"dashboard is not JSON: ${e.getMessage}")
      uid  <- Option(tree.get("uid")).filter(_.isTextual).map(_.asText).filter(_.nonEmpty).toRight("dashboard without 'uid'")
    yield new Dashboard(uid, json)

  /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
  def unsafeFrom(json: String): Dashboard =
    from(json).fold(e => throw IllegalArgumentException(e), identity)
