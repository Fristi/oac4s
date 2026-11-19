package oac4s.signal

import oac4s.{HistogramDef, MetricDef}
import oac4s.filter.Filter

/** What is being measured over a window: the query part shared by alerts and dashboards. Only built via the
  * factories on [[Signal$ Signal]], which tie the filters to the labels of the given metric.
  *
  * On a counter, events are increments. On a histogram, events are observations (its `_count`), so [[Signal.count]]
  * and [[Signal.ratio]] work on both. [[Signal.quantile]], [[Signal.mean]], [[Signal.max]] and [[Signal.fractionAbove]]
  * are histogram-only.
  */
sealed trait Signal:
  /** The phantom type of the metric's labels (the singleton type of [[metric]]). */
  type Metric

  def metric: MetricDef[?]

  /** Problems that make the signal unusable, e.g. a quantile outside `(0, 1)`. Empty when valid. */
  final def validate: List[String] = this match
    case Signal.Quantile(_, _, q) if !(q > 0 && q < 1) => List(s"quantile must be in (0, 1), got $q")
    case Signal.FractionAbove(h, _, b) if !h.bounds.contains(b) =>
      List(s"bound $b is not a bucket boundary of ${h.name} (${h.bounds.mkString(", ")})")
    case _ => Nil

object Signal:
  /** A fraction of a set of base events, in `[0, 1]`. */
  sealed trait Fraction extends Signal:
    /** Selects the base events (the denominator). */
    def base: Filter[?]

  /** A statistic of a histogram's observations in the histogram's own unit. */
  sealed trait Measure[A] extends Signal:
    def metric: HistogramDef[A]
    def filter: Filter[?]

  /** Number of events of `metric` matching `filter` within the window; no data counts as zero. */
  final case class Count[M] private[Signal] (metric: MetricDef[?], filter: Filter[M]) extends Signal:
    type Metric = M

  /** Fraction of `base` events that also match `subset`: count(base && subset) / count(base). */
  final case class Ratio[M] private[Signal] (metric: MetricDef[?], base: Filter[M], subset: Filter[M])
      extends Fraction:
    type Metric = M

  /** Fraction of the observations matching `filter` that are greater than `bound` (in the recorded unit). `bound`
    * must be one of the histogram's bucket boundaries, so the value is exact.
    */
  final case class FractionAbove[M] private[Signal] (metric: HistogramDef[?], filter: Filter[M], bound: Double)
      extends Fraction:
    type Metric = M
    def base: Filter[M] = filter

  /** The `q`-quantile (e.g. `0.99`) of the observations matching `filter`, interpolated within buckets the way
    * Prometheus' `histogram_quantile` does.
    */
  final case class Quantile[M, A] private[Signal] (metric: HistogramDef[A], filter: Filter[M], q: Double)
      extends Measure[A]:
    type Metric = M

  /** Mean of the observations matching `filter`: sum / count. */
  final case class Mean[M, A] private[Signal] (metric: HistogramDef[A], filter: Filter[M]) extends Measure[A]:
    type Metric = M

  /** Largest observation matching `filter`. Backends without exact maxima (Prometheus classic histograms) only know
    * it to bucket resolution: the upper bound of the highest bucket with observations, like
    * `histogram_quantile(1, ...)`. Alerts on it therefore take bucket bounds as thresholds, see
    * `Alert.Measure`.
    */
  final case class Max[M, A] private[Signal] (metric: HistogramDef[A], filter: Filter[M]) extends Measure[A]:
    type Metric = M

  def count(metric: MetricDef[?])(filter: Filter[metric.type]): Count[metric.type] =
    new Count(metric, filter)

  def ratio(metric: MetricDef[?])(base: Filter[metric.type], subset: Filter[metric.type]): Ratio[metric.type] =
    new Ratio(metric, base, subset)

  def quantile[A](metric: HistogramDef[A])(q: Double, filter: Filter[metric.type]): Quantile[metric.type, A] =
    new Quantile(metric, filter, q)

  def mean[A](metric: HistogramDef[A])(filter: Filter[metric.type]): Mean[metric.type, A] =
    new Mean(metric, filter)

  def max[A](metric: HistogramDef[A])(filter: Filter[metric.type]): Max[metric.type, A] =
    new Max(metric, filter)

  def fractionAbove[A](metric: HistogramDef[A])(bound: A, filter: Filter[metric.type]): FractionAbove[metric.type] =
    new FractionAbove(metric, filter, metric.kind.toDouble(bound))
