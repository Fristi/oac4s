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
  *   - `A`: the signal per group, queried from `datasource` in its own language (see [[SignalQuery]])
  *   - `B`: a Grafana threshold expression on `A`, which is the rule's condition
  *
  * Grouped alerts are multi-dimensional rules: one alert instance per series `A` returns. Groups without data
  * follow the alert's [[OnMissingData]]:
  *   - `Default`: counts are zero for every expected group; other signals keep their last state (`KeepLast`, and
  *     missing series stay as they were for [[GrafanaAlertRenderer.KeepLastEvaluations]] evaluations)
  *   - `Resolve`: no data is OK, and missing series resolve on the next evaluation
  *   - `ShowNoData`, `NotifyNoData`: as `Resolve`, plus a companion rule `<id> no data` that fires once per group
  *     without data, labelled `severity=critical` and `oac4s_state=nodata`. Grafana can't show a state without
  *     notifying, so `ShowNoData` only adds `oac4s_notify=false` for notification policies to route on.
  *
  * The resulting [[RuleGroup]] serialises (`toJSON`) to the body of Grafana's
  * `PUT /api/v1/provisioning/folder/{folderUid}/rule-groups/{group}`.
  *
  * Build with [[GrafanaAlertRenderer.from]]: the group evaluation `interval` must be whole seconds.
  */
final class GrafanaAlertRenderer[D <: GrafanaDatasource] private (
    datasource: D,
    folderUid: String,
    interval: FiniteDuration
)(using query: SignalQuery[D])
    extends AlertRenderer[RuleGroup]:
  def rules(alert: Alert): List[Rule] = builders(alert).map(_.build())

  /** The alert's rules: one per severity, plus the no-data companion if the alert has one. */
  def builders(alert: Alert): List[RuleBuilder] =
    alert.thresholds.map((severity, threshold) => rule(alert, severity, threshold)) ++ noDataRule(alert).toList

  def rule(alert: Alert, severity: Severity, threshold: Double): RuleBuilder =
    val sev = severity.toString.toLowerCase
    val q   = query.rule(alert, threshold)
    val zeroed = alert.signal.isInstanceOf[Signal.Count[?]] && alert.onMissingData == OnMissingData.Default
    val b = base(alert, s"${alert.id} $sev", s"${alert.id}-$sev", q.expr, alert.comparator, q.threshold)
      .forArg(alert.pendingFor.filter(_ > Duration.Zero).fold("0s")(PromQL.duration))
      .labels((alert.labels ++ Map("severity" -> sev, "alert_id" -> alert.id)).asJava)
      .annotations(GrafanaAlertRenderer.annotations(alert, threshold).asJava)
    alert.onMissingData match
      case OnMissingData.Default if zeroed => b.noDataState(RuleNoDataState.OK)
      case OnMissingData.Default =>
        b.noDataState(RuleNoDataState.KEEP_LAST).missingSeriesEvalsToResolve(GrafanaAlertRenderer.KeepLastEvaluations)
      case _ => b.noDataState(RuleNoDataState.OK).missingSeriesEvalsToResolve(1L)

  /** Fires once per group without data, for alerts that show or notify no data. */
  def noDataRule(alert: Alert): Option[RuleBuilder] =
    val notify = alert.onMissingData match
      case OnMissingData.NotifyNoData => Some(true)
      case OnMissingData.ShowNoData   => Some(false)
      case _                          => None
    notify.map { n =>
      val labels = alert.labels ++ Map("severity" -> "critical", "alert_id" -> alert.id, GrafanaAlertRenderer.StateLabel -> "nodata") ++
        Option.unless(n)(GrafanaAlertRenderer.NotifyLabel -> "false")
      base(alert, s"${alert.id} no data", s"${alert.id}-nodata", query.missing(alert), Comparator.Above, 0)
        .forArg("0s")
        .noDataState(RuleNoDataState.OK)
        .missingSeriesEvalsToResolve(1L)
        .labels(labels.asJava)
        .annotations(Map("summary" -> s"${alert.description}: no data").asJava)
    }

  private def base(alert: Alert, title: String, uid: String, expr: String, comparator: Comparator, threshold: Double): RuleBuilder =
    RuleBuilder(title)
      .uid(GrafanaAlertRenderer.uid(uid))
      .folderUID(folderUid)
      .withQuery(
        QueryBuilder("A")
          .datasourceUid(datasource.uid)
          .relativeTimeRange(RelativeTimeRange(alert.window.toSeconds.max(1L), 0L))
          .model(query.model(datasource, expr, "A"))
      )
      .withQuery(
        QueryBuilder("B")
          .datasourceUid(GrafanaAlertRenderer.ExprDatasourceUid)
          .relativeTimeRange(RelativeTimeRange(alert.window.toSeconds.max(1L), 0L))
          .model(GrafanaAlertRenderer.threshold("B", "A", comparator, threshold))
      )
      .condition("B")
      .execErrState(RuleExecErrState.ERROR)

  def render(group: String, alerts: List[Alert]): RuleGroup =
    RuleGroupBuilder(group)
      .folderUid(folderUid)
      .interval(interval.toSeconds)
      .rules(alerts.flatMap(a => builders(a).map(_.ruleGroup(group): Builder[Rule])).asJava)
      .build()

  /** JSON body for Grafana's rule-group provisioning API. */
  def renderJson(group: String, alerts: List[Alert]): String = render(group, alerts).toJSON

  def writeTo(path: Path, group: String, alerts: List[Alert]): Path =
    Files.writeString(path, renderJson(group, alerts), StandardCharsets.UTF_8)

object GrafanaAlertRenderer:
  /** @param interval group evaluation interval; Grafana requires whole seconds */
  def from[D <: GrafanaDatasource](datasource: D, folderUid: String, interval: FiniteDuration = 1.minute)(using
      SignalQuery[D]
  ): Either[String, GrafanaAlertRenderer[D]] =
    Either.cond(
      interval.toSeconds >= 1 && interval.toMillis % 1000 == 0,
      new GrafanaAlertRenderer(datasource, folderUid, interval),
      s"interval must be whole seconds, got $interval"
    )

  /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
  def unsafeFrom[D <: GrafanaDatasource](datasource: D, folderUid: String, interval: FiniteDuration = 1.minute)(using
      SignalQuery[D]
  ): GrafanaAlertRenderer[D] =
    from(datasource, folderUid, interval).fold(e => throw IllegalArgumentException(e), identity)

  /** Data source UID Grafana reserves for server-side expressions. */
  val ExprDatasourceUid = "__expr__"

  /** Label of no-data companion rules. */
  val StateLabel = "oac4s_state"

  /** `false` on no-data companion rules of [[OnMissingData.ShowNoData]] alerts. */
  val NotifyLabel = "oac4s_notify"

  /** Evaluations a missing series keeps its state for under "keep last" (a week at a 10s interval). */
  val KeepLastEvaluations: java.lang.Long = 60480L

  /** `summary` and `threshold`; measure thresholds also carry the histogram's unit (e.g. `0.5 s`). */
  def annotations(alert: Alert, threshold: Double): Map[String, String] =
    val unit = alert match
      case m: Alert.Measure => m.signal.metric.effectiveUnit.fold("")(u => s" $u")
      case l: Alert.Level   => l.signal.metric.effectiveUnit.fold("")(u => s" $u")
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
