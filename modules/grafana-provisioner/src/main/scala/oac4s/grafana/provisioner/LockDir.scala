package oac4s.grafana.provisioner

import oac4s.grafana.GrafanaUid
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** A [[Manifest]] on disk: a reviewable, committed snapshot of what gets applied.
  * {{{
  * <dir>/<folderUid>/folder.json              {"uid": ..., "title": ...}
  * <dir>/<folderUid>/dashboards/<uid>.json    dashboard model
  * <dir>/<folderUid>/alerting/<group>.json    rule group provisioning body
  * }}}
  * Output is pretty-printed and stable, so regenerating unchanged definitions gives no diff.
  */
object LockDir:
  /** Files `write` would produce, keyed by path relative to the lock dir (`/`-separated). */
  def render(m: Manifest): Map[String, String] =
    m.folders.flatMap { fr =>
      val f      = fr.folder.uid
      val folder = s"$f/folder.json" -> Json.prettyPrint(Json.obj("uid" -> f, "title" -> fr.folder.title))
      val dashes = fr.dashboardsByUid.map((uid, j) => s"$f/dashboards/${GrafanaUid(uid)}.json" -> Json.prettyPrint(Json.parse(j)))
      val groups = fr.ruleGroupsByName.map((g, j) => s"$f/alerting/${GrafanaUid(g)}.json" -> Json.prettyPrint(Json.parse(j)))
      folder :: dashes ++ groups
    }.toMap

  /** Replaces `dir`'s JSON files with the rendered manifest; returns the written paths. */
  def write(dir: Path, m: Manifest): List[Path] =
    if Files.isDirectory(dir) then
      jsonFiles(dir).foreach(Files.delete)
      // Deepest first, so folders emptied above go too.
      Using.resource(Files.walk(dir))(_.iterator.asScala.filter(p => p != dir && Files.isDirectory(p)).toList)
        .sortBy(-_.getNameCount)
        .foreach(d => if Using.resource(Files.list(d))(!_.findAny.isPresent) then Files.delete(d))
    render(m).toList.sortBy(_._1).map { (rel, content) =>
      val p = dir.resolve(rel)
      Files.createDirectories(p.getParent)
      Files.writeString(p, content, StandardCharsets.UTF_8)
    }

  /** Files currently in `dir`, keyed like [[render]]. */
  def files(dir: Path): Map[String, String] =
    jsonFiles(dir).map(p => dir.relativize(p).iterator.asScala.mkString("/") -> Files.readString(p, StandardCharsets.UTF_8)).toMap

  def read(dir: Path): Manifest =
    require(Files.isDirectory(dir), s"lock dir $dir does not exist")
    val folders = Using.resource(Files.list(dir))(_.iterator.asScala.filter(Files.isDirectory(_)).toList.sortBy(_.toString))
    Manifest(folders.map { fd =>
      val metaFile = fd.resolve("folder.json")
      require(Files.isRegularFile(metaFile), s"$fd is not a folder: missing folder.json")
      val meta  = Json.parse(Files.readString(metaFile))
      val uid   = Json.text(meta, "uid").getOrElse(throw IllegalArgumentException(s"$fd/folder.json without uid"))
      val title = Json.text(meta, "title").getOrElse(uid)
      FolderResources(Folder(uid, title), jsonIn(fd.resolve("dashboards")), jsonIn(fd.resolve("alerting")))
    })

  private def jsonIn(dir: Path): List[String] =
    if !Files.isDirectory(dir) then Nil
    else Using.resource(Files.list(dir))(_.iterator.asScala.filter(_.toString.endsWith(".json")).toList.sortBy(_.toString))
      .map(Files.readString(_, StandardCharsets.UTF_8))

  private def jsonFiles(dir: Path): List[Path] =
    Using.resource(Files.walk(dir))(_.iterator.asScala.filter(p => Files.isRegularFile(p) && p.toString.endsWith(".json")).toList.sortBy(_.toString))
