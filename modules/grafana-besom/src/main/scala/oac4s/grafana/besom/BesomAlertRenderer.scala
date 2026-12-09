package oac4s.grafana.besom

import com.grafana.relocated.jackson.databind.ObjectMapper
import oac4s.alerts.{Alert, AlertRenderer}
import oac4s.alerts.grafana.{GrafanaAlertRenderer, GrafanaDatasource, SignalQuery}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** An alert rule group in the shape of the Grafana Pulumi provider's `grafana.alerting.RuleGroup`. The folder is
  * supplied when provisioning, so the group can depend on the folder resource.
  */
final case class RuleGroup(name: String, intervalSeconds: Int, rules: List[Rule])

/** One rule, mirroring `RuleGroupRuleArgs`. `noDataState` / `execErrState` use Grafana's API values (`OK`, `KeepLast`). */
final case class Rule(
    name: String,
    uid: String,
    condition: String,
    `for`: String,
    labels: Map[String, String],
    annotations: Map[String, String],
    noDataState: String,
    execErrState: String,
    missingSeriesEvalsToResolve: Option[Int],
    data: List[RuleQuery]
)

/** A query or expression of a rule, mirroring `RuleGroupRuleDataArgs`; `model` is JSON. Time range in seconds. */
final case class RuleQuery(refId: String, datasourceUid: String, from: Int, to: Int, model: String)

/** Renders alerts as typed rule groups for Pulumi. The rules are exactly those of [[GrafanaAlertRenderer]] (same
  * queries, thresholds, labels and no-data handling), converted field by field.
  *
  * Build with [[BesomAlertRenderer.from]]: the group evaluation `interval` must be whole seconds.
  */
final class BesomAlertRenderer[D <: GrafanaDatasource] private (underlying: GrafanaAlertRenderer[D], interval: FiniteDuration)
    extends AlertRenderer[RuleGroup]:
  def rules(alert: Alert): List[Rule] = underlying.rules(alert).map(BesomAlertRenderer.rule)

  def render(group: String, alerts: List[Alert]): RuleGroup =
    RuleGroup(group, interval.toSeconds.toInt, alerts.flatMap(rules))

object BesomAlertRenderer:
  /** @param interval group evaluation interval; Grafana requires whole seconds */
  def from[D <: GrafanaDatasource](datasource: D, interval: FiniteDuration = 1.minute)(using
      SignalQuery[D]
  ): Either[String, BesomAlertRenderer[D]] =
    // The folder only ends up in the SDK rule's `folderUID`, which is not carried over.
    GrafanaAlertRenderer.from(datasource, folderUid = "", interval).map(new BesomAlertRenderer(_, interval))

  /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
  def unsafeFrom[D <: GrafanaDatasource](datasource: D, interval: FiniteDuration = 1.minute)(using
      SignalQuery[D]
  ): BesomAlertRenderer[D] =
    from(datasource, interval).fold(e => throw IllegalArgumentException(e), identity)

  private val mapper = ObjectMapper()

  private def rule(r: com.grafana.foundation.alerting.Rule): Rule =
    // Query models are open-ended (`Dataquery` variants); their JSON is taken from the SDK's own serialisation.
    val models = mapper.readTree(r.toJSON).get("data").elements.asScala.map(q => mapper.writeValueAsString(q.get("model"))).toList
    Rule(
      name = r.title,
      uid = r.uid,
      condition = r.condition,
      `for` = r.forArg,
      labels = Option(r.labels).fold(Map.empty)(_.asScala.toMap),
      annotations = Option(r.annotations).fold(Map.empty)(_.asScala.toMap),
      noDataState = r.noDataState.Value(),
      execErrState = r.execErrState.Value(),
      missingSeriesEvalsToResolve = Option(r.missingSeriesEvalsToResolve).map(_.toInt),
      data = r.data.asScala.toList.zip(models).map((q, model) =>
        RuleQuery(q.refId, q.datasourceUid, q.relativeTimeRange.from.toInt, q.relativeTimeRange.to.toInt, model)
      )
    )
