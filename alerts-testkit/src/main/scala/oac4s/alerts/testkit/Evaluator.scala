package oac4s.alerts.testkit

import oac4s.CounterDef
import oac4s.alerts.*
import oac4s.filter.*
import scala.concurrent.duration.FiniteDuration

/** A single counter increment `delta` recorded at time `at`. */
final case class Sample(at: FiniteDuration, delta: Double)

/** Identity of a time series: metric name plus its label set. */
final case class SeriesKey(metric: String, labels: Map[String, String])

/** Pure, exact evaluation of the backend-neutral alert model over recorded samples.
  *
  * Semantics mirror the PromQL that `alerts-grafana` queries (built on `oac4s.promql`), minus Prometheus'
  * `increase()` extrapolation:
  *   - `increase` is the exact sum of deltas with `at - window < t <= at`
  *   - `Count` with no data is 0 (`or vector(0)`)
  *   - `Ratio` with an empty base has no value (division by zero / empty vector), so it never fires
  *   - `minEvents` (ratios only) requires `increase(base) >= n`
  */
object Evaluator:
  type Series = Map[SeriesKey, Vector[Sample]]

  /** PromQL label-matcher semantics: an absent label equals the empty string. */
  def matches(f: Filter[?], labels: Map[String, String]): Boolean =
    f.atoms.forall {
      case Filter.Eq(lv)    => labels.get(lv.key).contains(lv.value)
      case Filter.NotEq(lv) => !labels.get(lv.key).contains(lv.value)
      case Filter.In(k, vs) => labels.get(k).exists(v => vs.exists(_.value == v))
      case other            => sys.error(s"unexpected filter atom: $other")
    }

  def increase(series: Series, metric: CounterDef[?], filter: Filter[?], window: FiniteDuration, at: FiniteDuration): Double =
    val from = at - window
    series.iterator
      .filter((k, _) => k.metric == metric.name && matches(filter, k.labels))
      .flatMap(_._2)
      .collect { case Sample(t, d) if t > from && t <= at => d }
      .sum

  def signal(s: Signal, series: Series, window: FiniteDuration, at: FiniteDuration): Option[Double] = s match
    case Signal.Count(m, f) =>
      Some(increase(series, m, f, window, at))
    case Signal.Ratio(m, base, subset) =>
      val b = increase(series, m, base, window, at)
      Option.when(b > 0)(increase(series, m, base && subset, window, at) / b)

  def condition(alert: Alert, threshold: Double, series: Series, at: FiniteDuration): Boolean =
    val crossed = signal(alert.signal, series, alert.window, at).exists { v =>
      alert.comparator match
        case Comparator.Above => v > threshold
        case Comparator.Below => v < threshold
    }
    val enoughEvents = alert match
      case r: Alert.Ratio =>
        r.minEvents.forall(n => increase(series, r.signal.metric, r.signal.base, r.window, at) >= n)
      case _: Alert.Count => true
    crossed && enoughEvents
