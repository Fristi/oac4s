package oac4s.alerts

import oac4s.{CounterDef, Label, LabelValue}
import scala.concurrent.duration.{Duration, FiniteDuration}

/** Label matcher over the labels of metric `M`. Matchers hold [[LabelValue]]s, which can only be built from a
  * label's closed value set, so raw strings cannot leak into alert queries either.
  */
enum Filter[M]:
  case Eq(value: LabelValue[M])
  case NotEq(value: LabelValue[M])
  case In(key: String, values: List[LabelValue[M]])
  case And(left: Filter[M], right: Filter[M])
  case All()

  def &&(other: Filter[M]): Filter[M] = (this, other) match
    case (All(), f) => f
    case (f, All()) => f
    case (a, b)     => And(a, b)

  /** Flattened list of atomic matchers (everything is a conjunction). */
  def atoms: List[Filter[M]] = this match
    case And(l, r) => l.atoms ++ r.atoms
    case All()     => Nil
    case other     => List(other)

extension [M, V](l: Label[M, V])
  def ===(value: V): Filter[M]  = Filter.Eq(l := value)
  def =!=(value: V): Filter[M]  = Filter.NotEq(l := value)
  def in(values: V*): Filter[M] = Filter.In(l.key, values.map(l := _).toList)

/** What is being measured over the alert window. Only built via [[Signal.count]] / [[Signal.ratio]], which tie the
  * filters to the labels of the given metric.
  */
sealed trait Signal:
  def metric: CounterDef[?]

object Signal:
  /** Number of increments of `metric` matching `filter` within the window; no data counts as zero. */
  final case class Count[M] private[Signal] (metric: CounterDef[?], filter: Filter[M]) extends Signal

  /** Fraction of `base` events that also match `subset`: count(base && subset) / count(base). */
  final case class Ratio[M] private[Signal] (metric: CounterDef[?], base: Filter[M], subset: Filter[M])
      extends Signal

  def count(metric: CounterDef[?])(filter: Filter[metric.type]): Count[metric.type] =
    new Count(metric, filter)

  def ratio(metric: CounterDef[?])(base: Filter[metric.type], subset: Filter[metric.type]): Ratio[metric.type] =
    new Ratio(metric, base, subset)

enum Severity:
  case Warning, Critical

enum Comparator:
  case Above, Below

/** Backend-neutral alert definition, with one case per kind of signal. Each case sets its threshold type (a raw
  * count or a [[Percent]]) and only has the options that make sense for that signal.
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

  /** Fires when the fraction of `base` events that also match `subset` crosses the threshold. `minEvents` skips
    * evaluation while the window has fewer `base` events than that, so low traffic doesn't produce noisy ratios.
    */
  final case class Ratio private (
      id: String,
      description: String,
      signal: Signal.Ratio[?],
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
        signal: Signal.Ratio[?],
        window: FiniteDuration,
        critical: Percent,
        warning: Option[Percent] = None,
        comparator: Comparator = Comparator.Above,
        minEvents: Option[Long] = None,
        pendingFor: Option[FiniteDuration] = None,
        labels: Map[String, String] = Map.empty
    ): Either[String, Ratio] =
      val minEventsErrors = minEvents.collect { case n if n <= 0 => s"minEvents must be positive, got $n" }
      validated(id, common(id, window, pendingFor) ++ minEventsErrors)(
        new Ratio(id, description, signal, window, critical, warning, comparator, minEvents, pendingFor, labels)
      )

    /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
    def unsafeFrom(
        id: String,
        description: String,
        signal: Signal.Ratio[?],
        window: FiniteDuration,
        critical: Percent,
        warning: Option[Percent] = None,
        comparator: Comparator = Comparator.Above,
        minEvents: Option[Long] = None,
        pendingFor: Option[FiniteDuration] = None,
        labels: Map[String, String] = Map.empty
    ): Ratio =
      orThrow(from(id, description, signal, window, critical, warning, comparator, minEvents, pendingFor, labels))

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
