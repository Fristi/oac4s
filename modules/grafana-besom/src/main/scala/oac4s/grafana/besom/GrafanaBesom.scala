package oac4s.grafana.besom

import besom.*
import besom.api.grafana.{alerting, oss}
import besom.api.grafana.alerting.inputs.*
import oac4s.alerts.grafana.GrafanaAlertRenderer

/** Declares a [[Manifest]] as Pulumi resources of the Grafana provider.
  *
  * Pulumi state tracks what is managed, so unlike `grafana-provisioner` no ownership tag is needed: resources dropped
  * from the manifest are deleted on `pulumi up`, folders included. Logical names derive from uids, so edits update
  * resources in place:
  *   - `folder-<folderUid>`
  *   - `dashboard-<dashboardUid>`
  *   - `rulegroup-<folderUid>-<group>`
  *
  * Dashboards and rule groups take the folder resource's `uid` output, so Pulumi creates folders first.
  */
object GrafanaBesom:
  final case class Provisioned(folders: List[oss.Folder], dashboards: List[oss.Dashboard], ruleGroups: List[alerting.RuleGroup])

  /** @param provider an explicit Grafana provider; by default the stack config's `grafana:url` / `grafana:auth` */
  def provision(m: Manifest, provider: Option[ProviderResource] = None)(using Context): Output[Provisioned] =
    m.folders
      .map(folder(_, provider))
      .sequence
      .map(ps => Provisioned(ps.flatMap(_.folders), ps.flatMap(_.dashboards), ps.flatMap(_.ruleGroups)))

  private def folder(fr: FolderResources, provider: Option[ProviderResource])(using Context): Output[Provisioned] =
    val f = fr.folder
    for
      folder <- oss.Folder(s"folder-${f.uid}", oss.FolderArgs(uid = f.uid, title = f.title), opts(provider = provider))
      dashboards <- fr.dashboards.map { d =>
        oss.Dashboard(
          s"dashboard-${d.uid}",
          oss.DashboardArgs(configJson = d.json, folder = folder.uid, overwrite = true),
          opts(provider = provider)
        )
      }.sequence
      groups <- fr.ruleGroups.map { g =>
        alerting.RuleGroup(
          s"rulegroup-${f.uid}-${g.name}",
          alerting.RuleGroupArgs(folderUid = folder.uid, name = g.name, intervalSeconds = g.intervalSeconds, rules = g.rules.map(rule)),
          opts(provider = provider)
        )
      }.sequence
    yield Provisioned(List(folder), dashboards, groups)

  final case class NotificationsProvisioned(
      contactPoints: List[alerting.ContactPoint],
      muted: alerting.MuteTiming,
      policy: alerting.NotificationPolicy
  )

  /** Mute timing without intervals, so always active: what `oac4s_notify=false` alerts are routed through. */
  val AlwaysMuted = "oac4s-always-muted"

  /** Declares [[Notifications]] as contact points (`contactpoint-<name>`), the [[AlwaysMuted]] mute timing and the
    * organization's notification policy tree (`notification-policy`). `pulumi destroy` resets the tree to Grafana's
    * default.
    */
  def notifications(n: Notifications, provider: Option[ProviderResource] = None)(using Context): Output[NotificationsProvisioned] =
    for
      points <- n.contactPoints.map { cp =>
        alerting.ContactPoint(s"contactpoint-${cp.name}", contactPointArgs(cp), opts(provider = provider))
      }.sequence
      muted <- alerting.MuteTiming(
        s"mutetiming-$AlwaysMuted",
        alerting.MuteTimingArgs(name = AlwaysMuted, intervals = List(MuteTimingIntervalArgs())),
        opts(provider = provider)
      )
      // Referencing the resources' names (not the plain strings) makes the policy depend on them.
      byName  = n.contactPoints.map(_.name).zip(points.map(_.name)).toMap
      silenced = NotificationPolicyPolicyArgs(
        matchers = List(matcher(GrafanaAlertRenderer.NotifyLabel, "false")),
        contactPoint = byName(n.default.name),
        muteTimings = List(muted.name)
      )
      routes = n.routes.map(r =>
        NotificationPolicyPolicyArgs(
          matchers = r.matchers.toList.sorted.map(matcher),
          contactPoint = byName(r.contactPoint.name)
        )
      )
      policy <- alerting.NotificationPolicy(
        "notification-policy",
        alerting.NotificationPolicyArgs(
          contactPoint = byName(n.default.name),
          groupBies = n.groupBy,
          groupWait = seconds(n.groupWait),
          groupInterval = seconds(n.groupInterval),
          repeatInterval = seconds(n.repeatInterval),
          policies = silenced :: routes
        ),
        opts(provider = provider)
      )
    yield NotificationsProvisioned(points, muted, policy)

  private def contactPointArgs(cp: ContactPoint)(using Context): alerting.ContactPointArgs =
    val telegrams = cp.integrations.collect { case t: Integration.Telegram =>
      ContactPointTelegramArgs(
        token = t.botToken,
        chatId = t.chatId,
        messageThreadId = t.messageThreadId,
        disableNotifications = t.silent
      )
    }
    alerting.ContactPointArgs(name = cp.name, telegrams = telegrams)

  private def matcher(label: String, value: String)(using Context): NotificationPolicyPolicyMatcherArgs =
    NotificationPolicyPolicyMatcherArgs(label = label, `match` = "=", value = value)

  private def seconds(d: scala.concurrent.duration.FiniteDuration): String = s"${d.toSeconds}s"

  private def rule(r: Rule)(using Context): RuleGroupRuleArgs =
    RuleGroupRuleArgs(
      name = r.name,
      uid = r.uid,
      condition = r.condition,
      `for` = r.`for`,
      labels = r.labels,
      annotations = r.annotations,
      noDataState = r.noDataState,
      execErrState = r.execErrState,
      missingSeriesEvalsToResolve = r.missingSeriesEvalsToResolve,
      datas = r.data.map(q =>
        RuleGroupRuleDataArgs(
          refId = q.refId,
          datasourceUid = q.datasourceUid,
          relativeTimeRange = RuleGroupRuleDataRelativeTimeRangeArgs(from = q.from, to = q.to),
          model = q.model
        )
      )
    )
