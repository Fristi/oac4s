package oac4s.alerts

import scala.concurrent.duration.{Duration, FiniteDuration}

/** Signals live in the `signal` module, shared with dashboards. */
export oac4s.signal.Signal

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
      validated(id, common(id, window, pendingFor) ++ minEventsErrors(minEvents) ++ signal.validate)(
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
      validated(id, common(id, window, pendingFor) ++ thresholds ++ signal.validate ++ minEventsErrors(minEvents))(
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
