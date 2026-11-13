package oac4s.alerts.grafana

import oac4s.alerts.*
import oac4s.filter.Filter
import oac4s.promql.PromQL
import scala.concurrent.duration.FiniteDuration

/** PromQL for an alert's signal. The threshold comparison is left to Grafana (a threshold expression), so the
  * query returns the signal's value, or nothing when the alert must not be evaluated.
  */
object PromQLSignal:
  def signal(s: Signal, window: FiniteDuration): String = s match
    case Signal.Count(m, f) =>
      s"(${PromQL.increase(m, f, window)} or vector(0))"
    case Signal.Ratio(m, base, subset) =>
      s"((${PromQL.increase(m, base && subset, window)} or vector(0)) / ${PromQL.increase(m, base, window)})"
    case Signal.FractionAbove(h, f, bound) =>
      s"(1 - (${PromQL.bucketIncrease(h, f, bound, window)} / ${PromQL.increase(h, f, window)}))"
    case Signal.Quantile(h, f, q) =>
      s"histogram_quantile(${PromQL.num(q)}, ${PromQL.bucketIncrease(h, f, window)})"
    case Signal.Mean(h, f) =>
      s"(${PromQL.sumIncrease(h, f, window)} / ${PromQL.increase(h, f, window)})"

  /** The signal, gated so the query returns no data when it must not be evaluated: below `minEvents`, and for
    * histogram signals also when the window has no observations.
    */
  def query(alert: Alert): String =
    val value = signal(alert.signal, alert.window)
    def gate(cond: String, metric: oac4s.MetricDef[?], f: Filter[?]) =
      s"$value and on() (${PromQL.increase(metric, f, alert.window)} $cond)"
    def cutoff(minEvents: Option[Long]) = minEvents.fold("> 0")(n => s">= $n")
    alert match
      case r: Alert.Ratio =>
        r.signal match
          case fa: Signal.FractionAbove[?] => gate(cutoff(r.minEvents), fa.metric, fa.filter)
          case s: Signal.Ratio[?]          => r.minEvents.fold(value)(n => gate(s">= $n", s.metric, s.base))
      case m: Alert.Measure => gate(cutoff(m.minEvents), m.signal.metric, m.signal.filter)
      case _: Alert.Count   => value
