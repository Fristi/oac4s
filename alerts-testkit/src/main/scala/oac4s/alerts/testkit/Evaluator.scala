package oac4s.alerts.testkit

import oac4s.{CounterDef, HistogramDef, MetricDef}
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
  *   - events of a counter are its increments, events of a histogram are its observations (`_count`)
  *   - `Count` with no data is 0 (`or vector(0)`)
  *   - `Ratio` with an empty base has no value (division by zero / empty vector), so it never fires
  *   - `minEvents` requires `increase(base) >= n`
  *   - histogram measures and `FractionAbove` have no value without observations in the window
  *   - `Quantile` follows Prometheus' `histogram_quantile` over the definition's buckets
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

  /** Name of the series counting events of `metric`, as recorded by the test algebras. */
  def eventsName(metric: MetricDef[?]): String = metric match
    case c: CounterDef[?]   => c.name
    case h: HistogramDef[?] => s"${h.name}_count"

  /** Exact increase of the series named `name` that match `filter` (and `extra` labels, e.g. `le`). */
  def increase(
      series: Series,
      name: String,
      filter: Filter[?],
      window: FiniteDuration,
      at: FiniteDuration,
      extra: Map[String, String] = Map.empty
  ): Double =
    val from = at - window
    series.iterator
      .filter((k, _) => k.metric == name && matches(filter, k.labels) && extra.forall((ek, ev) => k.labels.get(ek).contains(ev)))
      .flatMap(_._2)
      .collect { case Sample(t, d) if t > from && t <= at => d }
      .sum

  /** Number of events of `metric` matching `filter` within the window. */
  def increase(series: Series, metric: MetricDef[?], filter: Filter[?], window: FiniteDuration, at: FiniteDuration): Double =
    increase(series, eventsName(metric), filter, window, at)

  /** Cumulative bucket counts of `h` within the window, by upper bound, ending with `+Inf`. */
  def buckets(series: Series, h: HistogramDef[?], filter: Filter[?], window: FiniteDuration, at: FiniteDuration): Vector[(Double, Double)] =
    def bucket(le: String) = increase(series, s"${h.name}_bucket", filter, window, at, Map("le" -> le))
    h.bounds.map(b => b -> bucket(TestHistogramAlgebra.le(b))) :+ (Double.PositiveInfinity -> bucket(TestHistogramAlgebra.Inf))

  /** Prometheus' `histogram_quantile` over cumulative `buckets` (sorted, last one `+Inf`); `None` without
    * observations.
    */
  def histogramQuantile(q: Double, buckets: Vector[(Double, Double)]): Option[Double] =
    val total = buckets.last._2
    Option.when(total > 0 && buckets.size >= 2) {
      val rank = q * total
      val b    = buckets.indexWhere(_._2 >= rank)
      if b == buckets.size - 1 then buckets(buckets.size - 2)._1
      else if b == 0 && buckets(0)._1 <= 0 then buckets(0)._1
      else
        val (start, below) = if b == 0 then (0.0, 0.0) else buckets(b - 1)
        val (end, count)   = buckets(b)
        start + (end - start) * ((rank - below) / (count - below))
    }

  def signal(s: Signal, series: Series, window: FiniteDuration, at: FiniteDuration): Option[Double] =
    def observations(h: HistogramDef[?], f: Filter[?]) = increase(series, h, f, window, at)
    s match
      case Signal.Count(m, f) =>
        Some(increase(series, m, f, window, at))
      case Signal.Ratio(m, base, subset) =>
        val b = increase(series, m, base, window, at)
        Option.when(b > 0)(increase(series, m, base && subset, window, at) / b)
      case Signal.FractionAbove(h, f, bound) =>
        val n = observations(h, f)
        Option.when(n > 0) {
          val le = increase(series, s"${h.name}_bucket", f, window, at, Map("le" -> TestHistogramAlgebra.le(bound)))
          1 - le / n
        }
      case Signal.Quantile(h, f, q) =>
        histogramQuantile(q, buckets(series, h, f, window, at))
      case Signal.Mean(h, f) =>
        val n = observations(h, f)
        Option.when(n > 0)(increase(series, s"${h.name}_sum", f, window, at) / n)

  def condition(alert: Alert, threshold: Double, series: Series, at: FiniteDuration): Boolean =
    val crossed = signal(alert.signal, series, alert.window, at).exists { v =>
      alert.comparator match
        case Comparator.Above => v > threshold
        case Comparator.Below => v < threshold
    }
    def atLeast(n: Option[Long], metric: MetricDef[?], filter: Filter[?]) =
      n.forall(n => increase(series, metric, filter, alert.window, at) >= n)
    val enoughEvents = alert match
      case r: Alert.Ratio   => atLeast(r.minEvents, r.signal.metric, r.signal.base)
      case m: Alert.Measure => atLeast(m.minEvents, m.signal.metric, m.signal.filter)
      case _: Alert.Count   => true
    crossed && enoughEvents
