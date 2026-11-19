package oac4s.alerts.grafana

import oac4s.alerts.*
import oac4s.promql.{PromQL, PrometheusNaming, Range, Shape}
import oac4s.promql.PromQLSignal as Q
import scala.concurrent.duration.FiniteDuration

/** PromQL for an alert's rules. The threshold comparison is left to Grafana (a threshold expression), so a query
  * returns the signal's value per group, and no series for groups that must not be evaluated.
  *
  * A group has data when it has at least `max(1, minEvents)` base events in the window. Groups without data are
  * left out (Grafana then treats them as missing series), except for counts under [[OnMissingData.Default]], which
  * are zero for every expected group.
  */
object PromQLSignal:
  /** A rule's query and the value Grafana compares it with (using the alert's comparator). */
  final case class RuleQuery(expr: String, threshold: Double)

  def signal(s: Signal, window: FiniteDuration): String = Q.signal(s, window)

  /** The query of the alert's critical rule. */
  def query(alert: Alert): String = query(alert, alert.thresholds.last._2).expr

  def query(alert: Alert, threshold: Double): RuleQuery =
    val sh   = shape(alert)
    val gate = s" and ${on(alert)} (${present(alert)})"
    alert.signal match
      case c: Signal.Count[?] if alert.onMissingData == OnMissingData.Default =>
        val v = Q.signal(c, sh) // ungrouped: `or vector(0)`
        RuleQuery(if alert.groupBy.isEmpty then v else s"($v or (${Q.expectedGroups(alert.expectedGroups)} * 0))", threshold)
      case Signal.Count(m, f) =>
        RuleQuery(PromQL.aggregate(PrometheusNaming.eventsName(m), f, sh) + gate, threshold)
      case Signal.Max(h, f) =>
        // The max is above a bucket bound exactly when some observation is.
        RuleQuery(Q.exceeding(h, f, threshold, sh) + gate, 0)
      case s =>
        RuleQuery(Q.signal(s, sh) + gate, threshold)

  /** One series per expected group without data, valued 1. Empty when every group has data. */
  def missing(alert: Alert): String =
    s"${Q.expectedGroups(alert.expectedGroups)} unless ${on(alert)} (${present(alert)})"

  /** Base events per group, at least `max(1, minEvents)` of them. */
  def present(alert: Alert): String =
    val (m, f) = base(alert.signal)
    val cutoff = alert.minEvents.fold("> 0")(n => s">= $n")
    s"${Q.events(m, f, shape(alert))} $cutoff"

  private def shape(alert: Alert) = Shape(Range.Fixed(alert.window), by = alert.groupKeys)

  private def on(alert: Alert) = s"on(${alert.groupKeys.mkString(", ")})"

  private def base(s: Signal): (oac4s.MetricDef[?], oac4s.filter.Filter[?]) = s match
    case Signal.Count(m, f)            => (m, f)
    case Signal.Ratio(m, b, _)         => (m, b)
    case Signal.FractionAbove(h, f, _) => (h, f)
    case Signal.Quantile(h, f, _)      => (h, f)
    case Signal.Max(h, f)              => (h, f)
    case Signal.Mean(h, f)             => (h, f)
