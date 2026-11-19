package oac4s.alerts.datadog

import com.datadog.api.client.JSON
import com.datadog.api.client.v1.model.{Monitor, MonitorOptions, MonitorThresholds, MonitorType}
import oac4s.alerts.*
import scala.jdk.CollectionConverters.*

/** One alert rendered as Datadog monitors.
  *
  * Without `minEvents`, [[signal]] is the only monitor and it notifies. Datadog metric queries can't be gated on a
  * second condition, so an alert with `minEvents` is split into [[signal]] and [[gate]] (enough events), both
  * silent, plus a composite `signal && gate` that notifies. A composite refers to monitors by id, which Datadog only
  * assigns on creation: create `signal` and `gate` first, then [[composite]] with their ids.
  */
final case class DatadogAlert(alertId: String, signal: Monitor, gate: Option[Monitor], private val notifying: Monitor):
  /** The monitor that notifies once `signal` and `gate` exist, or `None` when `signal` notifies itself. */
  def composite(signalId: Long, gateId: Long): Option[Monitor] =
    gate.map(_ => DatadogMonitorRenderer.copy(notifying).query(s"$signalId && $gateId"))

/** Renders alerts as Datadog monitors, built with the official `datadog-api-client` models.
  *
  * Each alert is one `query alert` monitor carrying both the warning and the critical threshold, tagged
  * `alert_id:<id>`, `alert_group:<group>`, the alert's labels and `tags`. `message` sets the notification text
  * (e.g. to append `@slack-...` handles); it defaults to the description.
  *
  * Rendering fails (`Left`) for alerts Datadog can't express: windows that aren't whole minutes, quantiles other
  * than p50/p75/p90/p95/p99, and warning thresholds on the wrong side of the critical one.
  */
final class DatadogMonitorRenderer(tags: List[String] = Nil, message: Alert => String = _.description)
    extends AlertRenderer[Either[List[String], List[DatadogAlert]]]:

  def render(group: String, alerts: List[Alert]): Either[List[String], List[DatadogAlert]] =
    val results = alerts.map(a => alert(group, a).left.map(e => s"alert '${a.id}': $e"))
    val errors  = results.collect { case Left(e) => e }
    Either.cond(errors.isEmpty, results.collect { case Right(a) => a }, errors)

  def alert(group: String, a: Alert): Either[String, DatadogAlert] =
    for
      _     <- thresholdOrder(a)
      query <- DatadogQuery.query(a)
      gate  <- DatadogQuery.gate(a).fold(Right(None))(_.map(Some(_)))
    yield
      val allTags   = (s"alert_id:${a.id}" :: s"alert_group:$group" :: a.labels.toList.map((k, v) => s"$k:$v")) ++ tags
      val name      = s"[${a.id}] ${a.description}"
      val notifying = monitor(MonitorType.QUERY_ALERT, name, message(a), allTags, Some(thresholds(a)), Some(a))
      gate match
        case None => DatadogAlert(a.id, notifying.query(query), None, notifying)
        case Some(g) =>
          val silent   = s"Part of ${a.id}; the composite monitor notifies."
          val signal   = monitor(MonitorType.QUERY_ALERT, s"$name (signal)", silent, allTags, Some(thresholds(a)), Some(a)).query(query)
          val gateMon  = monitor(MonitorType.QUERY_ALERT, s"$name (min events)", silent, allTags, None, None).query(g)
          val composed = monitor(MonitorType.COMPOSITE, name, message(a), allTags, None, None)
          DatadogAlert(a.id, signal, Some(gateMon), composed)

  private def thresholds(a: Alert): MonitorThresholds =
    a.thresholds.foldLeft(MonitorThresholds()) {
      case (t, (Severity.Critical, v)) => t.critical(v)
      case (t, (Severity.Warning, v))  => t.warning(v)
    }

  private def thresholdOrder(a: Alert): Either[String, Unit] =
    val m = a.thresholds.toMap
    (m.get(Severity.Warning), m.get(Severity.Critical)) match
      case (Some(w), Some(c)) if a.comparator == Comparator.Above && w >= c =>
        Left(s"Datadog needs the warning threshold below the critical one, got $w >= $c")
      case (Some(w), Some(c)) if a.comparator == Comparator.Below && w <= c =>
        Left(s"Datadog needs the warning threshold above the critical one, got $w <= $c")
      case _ => Right(())

  /** `on_missing_data` is set on query monitors of `alert`; it replaces `notify_no_data`, which Datadog rejects next to it. */
  private def monitor(tpe: MonitorType, name: String, msg: String, tags: List[String], thresholds: Option[MonitorThresholds], alert: Option[Alert]): Monitor =
    val base    = MonitorOptions().requireFullWindow(false).includeTags(true)
    val options = alert.fold(base.notifyNoData(false))(a => base.onMissingData(DatadogQuery.onMissingData(a.onMissingData)))
    Monitor().`type`(tpe).name(name).message(msg).tags(tags.asJava).options(thresholds.fold(options)(options.thresholds))

object DatadogMonitorRenderer:
  private val mapper = JSON.getDefault.getMapper

  /** JSON body for Datadog's `POST /api/v1/monitor`. */
  def toJson(m: Monitor): String = mapper.writeValueAsString(m)

  private[datadog] def copy(m: Monitor): Monitor = mapper.readValue(toJson(m), classOf[Monitor])
