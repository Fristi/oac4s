package oac4s.alerts

import oac4s.{HistogramDef, MetricDef}
import oac4s.filter.Filter
import scala.concurrent.duration.{Duration, FiniteDuration}

/** What is being measured over the alert window. Only built via the factories on [[Signal$ Signal]], which tie the
  * filters to the labels of the given metric.
  *
  * On a counter, events are increments. On a histogram, events are observations (its `_count`), so [[Signal.count]]
  * and [[Signal.ratio]] work on both. [[Signal.quantile]], [[Signal.mean]] and [[Signal.fractionAbove]] are
  * histogram-only.
  */
sealed trait Signal:
  def metric: MetricDef[?]

object Signal:
  /** A fraction of a set of base events, alerted on with [[Alert.Ratio]] (`Percent` thresholds, `minEvents`). */
  sealed trait Fraction extends Signal:
    /** Selects the base events (the denominator); `minEvents` counts these. */
    def base: Filter[?]

  /** A statistic of a histogram's observations in the histogram's own unit, alerted on with [[Alert.Measure]]. */
  sealed trait Measure[A] extends Signal:
    def metric: HistogramDef[A]
    def filter: Filter[?]

  /** Number of events of `metric` matching `filter` within the window; no data counts as zero. */
  final case class Count[M] private[Signal] (metric: MetricDef[?], filter: Filter[M]) extends Signal

  /** Fraction of `base` events that also match `subset`: count(base && subset) / count(base). */
  final case class Ratio[M] private[Signal] (metric: MetricDef[?], base: Filter[M], subset: Filter[M])
      extends Fraction

  /** Fraction of the observations matching `filter` that are greater than `bound` (in the recorded unit). `bound`
    * must be one of the histogram's bucket boundaries, so the value is exact.
    */
  final case class FractionAbove[M] private[Signal] (metric: HistogramDef[?], filter: Filter[M], bound: Double)
      extends Fraction:
    def base: Filter[M] = filter

  /** The `q`-quantile (e.g. `0.99`) of the observations matching `filter`, interpolated within buckets the way
    * Prometheus' `histogram_quantile` does.
    */
  final case class Quantile[M, A] private[Signal] (metric: HistogramDef[A], filter: Filter[M], q: Double)
      extends Measure[A]

  /** Mean of the observations matching `filter`: sum / count. */
  final case class Mean[M, A] private[Signal] (metric: HistogramDef[A], filter: Filter[M]) extends Measure[A]

  def count(metric: MetricDef[?])(filter: Filter[metric.type]): Count[metric.type] =
    new Count(metric, filter)

  def ratio(metric: MetricDef[?])(base: Filter[metric.type], subset: Filter[metric.type]): Ratio[metric.type] =
    new Ratio(metric, base, subset)

  def quantile[A](metric: HistogramDef[A])(q: Double, filter: Filter[metric.type]): Quantile[metric.type, A] =
    new Quantile(metric, filter, q)

  def mean[A](metric: HistogramDef[A])(filter: Filter[metric.type]): Mean[metric.type, A] =
    new Mean(metric, filter)

  def fractionAbove[A](metric: HistogramDef[A])(bound: A, filter: Filter[metric.type]): FractionAbove[metric.type] =
    new FractionAbove(metric, filter, metric.kind.toDouble(bound))

enum Severity:
  case Warning, Critical

enum Comparator:
  case Above, Below

/** Backend-neutral alert definition, with one case per kind of signal. Each case sets its threshold type (a raw
  * count, a [[Percent]], or a value in the histogram's unit) and only has the options that make sense for it.
  *
  * You can only build one through the validating factories on the case companions: `from` returns an `Either` and
  * `unsafeFrom` throws (handy for statically known alerts and tests). So every `Alert` value is valid.
  */
sealed trait Alert extends Product with Serializable:
  def id: String
  def description: String
  def signal: Signal
  def window: FiniteDuration
  def comparator: Comparator
  def pendingFor: Option[FiniteDuration]
  def labels: Map[String, String]

  /** Thresholds in the signal's own scale (ratios as fractions in `[0, 1]`), warning first. */
  def thresholds: List[(Severity, Double)]

object Alert:
  /** Fires when the number of matching events in the window crosses the threshold. */
  final case class Count private (
      id: String,
      description: String,
      signal: Signal.Count[?],
      window: FiniteDuration,
      critical: Double,
      warning: Option[Double],
      comparator: Comparator,
      pendingFor: Option[FiniteDuration],
      labels: Map[String, String]
  ) extends Alert:
    def thresholds: List[(Severity, Double)] =
      warning.map(Severity.Warning -> _).toList :+ (Severity.Critical -> critical)

  object Count:
    def from(
        id: String,
        description: String,
        signal: Signal.Count[?],
        window: FiniteDuration,
        critical: Double,
        warning: Option[Double] = None,
        comparator: Comparator = Comparator.Above,
        pendingFor: Option[FiniteDuration] = None,
        labels: Map[String, String] = Map.empty
    ): Either[String, Count] =
      val thresholdErrors = (critical :: warning.toList).collect {
        case t if !java.lang.Double.isFinite(t) => s"thresholds must be finite, got $t"
      }
      validated(id, common(id, window, pendingFor) ++ thresholdErrors)(
        new Count(id, description, signal, window, critical, warning, comparator, pendingFor, labels)
      )

    /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
    def unsafeFrom(
        id: String,
        description: String,
        signal: Signal.Count[?],
        window: FiniteDuration,
        critical: Double,
        warning: Option[Double] = None,
        comparator: Comparator = Comparator.Above,
        pendingFor: Option[FiniteDuration] = None,
        labels: Map[String, String] = Map.empty
    ): Count =
      orThrow(from(id, description, signal, window, critical, warning, comparator, pendingFor, labels))

  /** Fires when a fraction ([[Signal.Ratio]] or [[Signal.FractionAbove]]) crosses the threshold. `minEvents` skips
    * evaluation while the window has fewer `base` events than that, so low traffic doesn't produce noisy ratios.
    */
  final case class Ratio private (
      id: String,
      description: String,
      signal: Signal.Fraction,
      window: FiniteDuration,
      critical: Percent,
      warning: Option[Percent],
      comparator: Comparator,
      minEvents: Option[Long],
      pendingFor: Option[FiniteDuration],
      labels: Map[String, String]
  ) extends Alert:
    def thresholds: List[(Severity, Double)] =
      (warning.map(Severity.Warning -> _).toList :+ (Severity.Critical -> critical)).map((s, p) => s -> p.fraction)

  object Ratio:
    def from(
        id: String,
        description: String,
        signal: Signal.Fraction,
        window: FiniteDuration,
        critical: Percent,
        warning: Option[Percent] = None,
        comparator: Comparator = Comparator.Above,
        minEvents: Option[Long] = None,
        pendingFor: Option[FiniteDuration] = None,
        labels: Map[String, String] = Map.empty
    ): Either[String, Ratio] =
      val boundErrors = signal match
        case Signal.FractionAbove(h, _, b) if !h.bounds.contains(b) =>
          List(s"bound $b is not a bucket boundary of ${h.name} (${h.bounds.mkString(", ")})")
        case _ => Nil
      validated(id, common(id, window, pendingFor) ++ minEventsErrors(minEvents) ++ boundErrors)(
        new Ratio(id, description, signal, window, critical, warning, comparator, minEvents, pendingFor, labels)
      )

    /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
    def unsafeFrom(
        id: String,
        description: String,
        signal: Signal.Fraction,
        window: FiniteDuration,
        critical: Percent,
        warning: Option[Percent] = None,
        comparator: Comparator = Comparator.Above,
        minEvents: Option[Long] = None,
        pendingFor: Option[FiniteDuration] = None,
        labels: Map[String, String] = Map.empty
    ): Ratio =
      orThrow(from(id, description, signal, window, critical, warning, comparator, minEvents, pendingFor, labels))

  /** Fires when a statistic of a histogram's observations (a quantile or the mean) crosses the threshold.
    * Thresholds are given in the histogram's own type and converted like recorded values, e.g. `Milliseconds(500)`
    * on a histogram recorded in seconds. Windows without observations have no value and never fire; `minEvents`
    * raises that cutoff, since quantiles of a handful of observations are noisy.
    */
  final case class Measure private (
      id: String,
      description: String,
      signal: Signal.Measure[?],
      window: FiniteDuration,
      critical: Double,
      warning: Option[Double],
      comparator: Comparator,
      minEvents: Option[Long],
      pendingFor: Option[FiniteDuration],
      labels: Map[String, String]
  ) extends Alert:
    def thresholds: List[(Severity, Double)] =
      warning.map(Severity.Warning -> _).toList :+ (Severity.Critical -> critical)

  object Measure:
    def from[A](
        id: String,
        description: String,
        signal: Signal.Measure[A],
        window: FiniteDuration,
        critical: A,
        warning: Option[A] = None,
        comparator: Comparator = Comparator.Above,
        minEvents: Option[Long] = None,
        pendingFor: Option[FiniteDuration] = None,
        labels: Map[String, String] = Map.empty
    ): Either[String, Measure] =
      val toDouble   = signal.metric.kind.toDouble
      val crit       = toDouble(critical)
      val warn       = warning.map(toDouble)
      val thresholds = (crit :: warn.toList).collect {
        case t if !java.lang.Double.isFinite(t) => s"thresholds must be finite, got $t"
      }
      val quantile = signal match
        case Signal.Quantile(_, _, q) if !(q > 0 && q < 1) => List(s"quantile must be in (0, 1), got $q")
        case _                                             => Nil
      validated(id, common(id, window, pendingFor) ++ thresholds ++ quantile ++ minEventsErrors(minEvents))(
        new Measure(id, description, signal, window, crit, warn, comparator, minEvents, pendingFor, labels)
      )

    /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
    def unsafeFrom[A](
        id: String,
        description: String,
        signal: Signal.Measure[A],
        window: FiniteDuration,
        critical: A,
        warning: Option[A] = None,
        comparator: Comparator = Comparator.Above,
        minEvents: Option[Long] = None,
        pendingFor: Option[FiniteDuration] = None,
        labels: Map[String, String] = Map.empty
    ): Measure =
      orThrow(from(id, description, signal, window, critical, warning, comparator, minEvents, pendingFor, labels))

  private def minEventsErrors(minEvents: Option[Long]): List[String] =
    minEvents.collect { case n if n <= 0 => s"minEvents must be positive, got $n" }.toList

  private def common(id: String, window: FiniteDuration, pendingFor: Option[FiniteDuration]): List[String] =
    List(
      Option.when(id.isEmpty)("id must not be empty"),
      Option.when(window.toMillis <= 0)(s"window must be at least 1ms, got $window"),
      pendingFor.collect { case d if d < Duration.Zero => s"pendingFor must not be negative, got $d" }
    ).flatten

  private def validated[A](id: String, errors: List[String])(a: => A): Either[String, A] =
    Either.cond(errors.isEmpty, a, errors.mkString(s"alert '$id': ", "; ", ""))

  private def orThrow[A](e: Either[String, A]): A =
    e.fold(msg => throw IllegalArgumentException(msg), identity)

/** Renders a group of alerts to a backend-specific artifact. */
trait AlertRenderer[Out]:
  def render(group: String, alerts: List[Alert]): Out
