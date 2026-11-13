package oac4s.alerts.grafana

import com.grafana.foundation.alerting.{QueryBuilder, RelativeTimeRange, Rule, RuleBuilder, RuleExecErrState, RuleGroup, RuleGroupBuilder, RuleNoDataState}
import com.grafana.foundation.cog.Builder
import com.grafana.foundation.cog.variants.{Dataquery, UnknownDataquery}
import com.grafana.foundation.common.DataSourceRef
import com.grafana.foundation.expr.{ExprTypeThresholdConditionsBuilder, ExprTypeThresholdConditionsEvaluatorBuilder, ExprTypeThresholdConditionsEvaluatorType, TypeThresholdBuilder}
import com.grafana.relocated.jackson.core.`type`.TypeReference
import com.grafana.relocated.jackson.databind.ObjectMapper
import oac4s.alerts.*
import oac4s.promql.PromQL
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** Renders alerts as a Grafana-managed alert rule group, built with the Grafana Foundation SDK.
  *
  * Every `(severity, threshold)` of an alert becomes one rule with two queries:
  *   - `A`: the signal, queried from `datasource` in its own language (see [[SignalQuery]])
  *   - `B`: a Grafana threshold expression on `A`, which is the rule's condition
  *
  * The resulting [[RuleGroup]] serialises (`toJSON`) to the body of Grafana's
  * `PUT /api/v1/provisioning/folder/{folderUid}/rule-groups/{group}`.
  *
  * @param interval group evaluation interval; Grafana requires whole seconds
  */
final class GrafanaAlertRenderer[D <: GrafanaDatasource](
    datasource: D,
    folderUid: String,
    interval: FiniteDuration = 1.minute
)(using query: SignalQuery[D])
    extends AlertRenderer[RuleGroup]:
  require(interval.toSeconds >= 1 && interval.toMillis % 1000 == 0, s"interval must be whole seconds, got $interval")

  def rules(alert: Alert): List[Rule] =
    alert.thresholds.map((severity, threshold) => rule(alert, severity, threshold).build())

  def rule(alert: Alert, severity: Severity, threshold: Double): RuleBuilder =
    val sev = severity.toString.toLowerCase
    RuleBuilder(s"${alert.id} $sev")
      .uid(GrafanaAlertRenderer.uid(s"${alert.id}-$sev"))
      .folderUID(folderUid)
      .withQuery(
        QueryBuilder("A")
          .datasourceUid(datasource.uid)
          .relativeTimeRange(RelativeTimeRange(alert.window.toSeconds.max(1L), 0L))
          .model(query.model(datasource, alert, "A"))
      )
      .withQuery(
        QueryBuilder("B")
          .datasourceUid(GrafanaAlertRenderer.ExprDatasourceUid)
          .relativeTimeRange(RelativeTimeRange(alert.window.toSeconds.max(1L), 0L))
          .model(GrafanaAlertRenderer.threshold("B", "A", alert.comparator, threshold))
      )
      .condition("B")
      .forArg(alert.pendingFor.filter(_ > Duration.Zero).fold("0s")(PromQL.duration))
      // Empty results (ratio with no traffic, or below minEvents) must not fire.
      .noDataState(RuleNoDataState.OK)
      .execErrState(RuleExecErrState.ERROR)
      .labels((alert.labels ++ Map("severity" -> sev, "alert_id" -> alert.id)).asJava)
      .annotations(GrafanaAlertRenderer.annotations(alert, threshold).asJava)

  def render(group: String, alerts: List[Alert]): RuleGroup =
    RuleGroupBuilder(group)
      .folderUid(folderUid)
      .interval(interval.toSeconds)
      .rules(alerts.flatMap(a => a.thresholds.map((s, t) => rule(a, s, t).ruleGroup(group): Builder[Rule])).asJava)
      .build()

  /** JSON body for Grafana's rule-group provisioning API. */
  def renderJson(group: String, alerts: List[Alert]): String = render(group, alerts).toJSON

  def writeTo(path: Path, group: String, alerts: List[Alert]): Path =
    Files.writeString(path, renderJson(group, alerts), StandardCharsets.UTF_8)

object GrafanaAlertRenderer:
  /** Data source UID Grafana reserves for server-side expressions. */
  val ExprDatasourceUid = "__expr__"

  /** `summary` and `threshold`; measure thresholds also carry the histogram's unit (e.g. `0.5 s`). */
  def annotations(alert: Alert, threshold: Double): Map[String, String] =
    val unit = alert match
      case m: Alert.Measure => m.signal.metric.effectiveUnit.fold("")(u => s" $u")
      case _                => ""
    Map("summary" -> alert.description, "threshold" -> s"$threshold$unit")

  private val mapper       = ObjectMapper()

  /** Grafana UID, see [[oac4s.grafana.GrafanaUid]]. */
  def uid(raw: String): String = oac4s.grafana.GrafanaUid(raw)

  /** Threshold expression on `input`. The Java SDK's `expr` types don't implement `Dataquery`, so the typed
    * model is carried over as a generic one with identical JSON.
    */
  def threshold(refId: String, input: String, comparator: Comparator, value: Double): Builder[Dataquery] =
    val evaluator = comparator match
      case Comparator.Above => ExprTypeThresholdConditionsEvaluatorType.GT
      case Comparator.Below => ExprTypeThresholdConditionsEvaluatorType.LT
    val model = TypeThresholdBuilder()
      .refId(refId)
      .datasource(DataSourceRef(ExprDatasourceUid, ExprDatasourceUid))
      .expression(input)
      .conditions(
        List[Builder[com.grafana.foundation.expr.ExprTypeThresholdConditions]](
          ExprTypeThresholdConditionsBuilder().evaluator(
            ExprTypeThresholdConditionsEvaluatorBuilder().`type`(evaluator).params(List(java.lang.Double.valueOf(value)).asJava)
          )
        ).asJava
      )
      .build()
    val fields = mapper.readValue(model.toJSON, new TypeReference[java.util.Map[String, Object]] {})
    () =>
      val q = UnknownDataquery()
      q.genericFields.putAll(fields)
      q
