package oac4s.alerts.grafana

import oac4s.alerts.*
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

  /** The signal, gated by `minEvents` for ratios: below the cutoff the query returns no data. */
  def query(alert: Alert): String =
    val value = signal(alert.signal, alert.window)
    alert match
      case r: Alert.Ratio =>
        r.minEvents.fold(value) { n =>
          s"$value and on() (${PromQL.increase(r.signal.metric, r.signal.base, r.window)} >= $n)"
        }
      case _: Alert.Count => value
