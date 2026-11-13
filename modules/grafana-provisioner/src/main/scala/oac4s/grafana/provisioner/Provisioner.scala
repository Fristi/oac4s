package oac4s.grafana.provisioner

enum Action:
  case Create, Update, Unchanged, Delete

enum Resource:
  case Folder(uid: String, title: String)
  case Dashboard(folderUid: String, uid: String)
  case RuleGroup(folderUid: String, name: String)

  def describe: String = this match
    case Folder(uid, title)     => s"folder $uid ($title)"
    case Dashboard(f, uid)      => s"dashboard $f/$uid"
    case RuleGroup(f, name)     => s"rule group $f/$name"

/** One step of a plan; `body` is the JSON to send for creates and updates. */
final case class Change(action: Action, resource: Resource, body: Option[String] = None):
  override def toString: String =
    val sign = action match
      case Action.Create    => "+"
      case Action.Update    => "~"
      case Action.Unchanged => "="
      case Action.Delete    => "-"
    s"$sign ${resource.describe}"

final case class ProvisionOptions(prune: Boolean = false, allowUiEdits: Boolean = false)

/** Reconciles a [[Manifest]] with a live Grafana, like `terraform plan` / `apply`.
  *
  *   - folders are created, or renamed when the title differs; they are never deleted
  *   - dashboards are upserted with `overwrite: true` and tagged [[ManagedTag]]
  *   - rule groups are replaced as a whole, so rules dropped from a group disappear
  *   - with `prune`, managed dashboards and rule groups in managed folders that the manifest no longer has are deleted
  */
object Provisioner:
  /** Marks dashboards owned by the provisioner, so `prune` never touches dashboards made elsewhere. */
  val ManagedTag = "oac4s-managed"

  def plan(m: Manifest, client: GrafanaClient, opts: ProvisionOptions = ProvisionOptions()): List[Change] =
    val folders = m.folders.map { fr =>
      val f = fr.folder
      val r = Resource.Folder(f.uid, f.title)
      client.folder(f.uid) match
        case None                                             => Change(Action.Create, r)
        case Some(remote) if Json.text(remote, "title") != Some(f.title) => Change(Action.Update, r)
        case Some(_)                                          => Change(Action.Unchanged, r)
    }
    val dashboards = for
      fr        <- m.folders
      (uid, js) <- fr.dashboardsByUid
    yield
      val desired = Json.withTag(Json.parse(js), ManagedTag)
      val r       = Resource.Dashboard(fr.folder.uid, uid)
      val action  = client.dashboard(uid) match
        case None => Action.Create
        case Some(remote) =>
          val sameFolder = remote.path("meta").path("folderUid").asText == fr.folder.uid
          if sameFolder && Json.matches(desired, remote.get("dashboard")) then Action.Unchanged else Action.Update
      Change(action, r, Some(Json.compact(desired)))
    val groups = for
      fr          <- m.folders
      (name, js)  <- fr.ruleGroupsByName
    yield
      val r      = Resource.RuleGroup(fr.folder.uid, name)
      val action = client.ruleGroup(fr.folder.uid, name) match
        case None                                             => Action.Create
        case Some(remote) if Json.matches(Json.withoutServerRuleFields(Json.parse(js)), remote) => Action.Unchanged
        case Some(_)                                          => Action.Update
      Change(action, r, Some(js))
    val deletes = if !opts.prune then Nil else prunable(m, client)
    folders ++ dashboards ++ groups ++ deletes

  private def prunable(m: Manifest, client: GrafanaClient): List[Change] =
    val managedFolders = m.folders.map(_.folder.uid).toSet
    val dashUids       = m.folders.flatMap(_.dashboardsByUid.map(_._1)).toSet
    val groupKeys      = m.folders.flatMap(fr => fr.ruleGroupsByName.map(g => fr.folder.uid -> g._1)).toSet
    val dashboards = client.dashboardsTagged(ManagedTag).sorted.collect {
      case (uid, f) if !dashUids(uid) => Change(Action.Delete, Resource.Dashboard(f, uid))
    }
    val groups = client.ruleGroups.toList.sorted.collect {
      case key @ (f, g) if managedFolders(f) && !groupKeys(key) => Change(Action.Delete, Resource.RuleGroup(f, g))
    }
    dashboards ++ groups

  /** Executes creates, updates and deletes of `changes` in order; returns the changes performed. */
  def apply(changes: List[Change], client: GrafanaClient, opts: ProvisionOptions = ProvisionOptions()): List[Change] =
    val todo = changes.filter(_.action != Action.Unchanged)
    todo.foreach { c =>
      (c.action, c.resource) match
        case (Action.Create, Resource.Folder(uid, t))   => client.createFolder(Folder(uid, t))
        case (Action.Update, Resource.Folder(uid, t))   => client.updateFolder(Folder(uid, t))
        case (Action.Create | Action.Update, Resource.Dashboard(f, _)) =>
          client.upsertDashboard(f, Json.parse(c.body.get))
        case (Action.Create | Action.Update, Resource.RuleGroup(f, g)) =>
          client.putRuleGroup(f, g, c.body.get, opts.allowUiEdits)
        case (Action.Delete, Resource.Dashboard(_, uid)) => client.deleteDashboard(uid)
        case (Action.Delete, Resource.RuleGroup(f, g))   => client.deleteRuleGroup(f, g)
        case (a, r)                                      => throw IllegalStateException(s"unsupported: $a ${r.describe}")
    }
    todo
