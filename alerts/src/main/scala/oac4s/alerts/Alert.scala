package oac4s.alerts

import oac4s.{CounterDef, Label, LabelValue}
import scala.concurrent.duration.FiniteDuration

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

/** What is being measured over the alert window. */
sealed trait Signal:
  type M
  def metric: CounterDef[?]

  /** The population an alert's `minEvents` cutoff is evaluated against. */
  def volume: Filter[M]

  /** How alert thresholds on this signal are expressed. */
  type Threshold

  /** The threshold in the signal's own scale (a raw count, or a fraction in `[0, 1]` for ratios). */
  def scale(t: Threshold): Double

object Signal:
  /** Number of increments of `metric` matching `filter` within the window; no data counts as zero. */
  final case class Count[M0](metric: CounterDef[?], filter: Filter[M0]) extends Signal:
    type M         = M0
    type Threshold = Double
    def volume: Filter[M0]       = filter
    def scale(t: Double): Double = t

  /** Fraction of `base` events that also match `subset`: count(base && subset) / count(base). Thresholds are
    * [[Percent]]s.
    */
  final case class Ratio[M0](metric: CounterDef[?], base: Filter[M0], subset: Filter[M0]) extends Signal:
    type M         = M0
    type Threshold = Percent
    def volume: Filter[M0]        = base
    def scale(t: Percent): Double = t.fraction

  def count(metric: CounterDef[?])(filter: Filter[metric.type]): Count[metric.type] =
    Count(metric, filter)

  def ratio(metric: CounterDef[?])(base: Filter[metric.type], subset: Filter[metric.type]): Ratio[metric.type] =
    Ratio(metric, base, subset)

enum Severity:
  case Warning, Critical

enum Comparator:
  case Above, Below

/** Backend-neutral alert definition. The threshold type depends on the signal: a `Double` for [[Signal.Count]], a
  * [[Percent]] for [[Signal.Ratio]].
  *
  * Not a case class: a generated `copy` can't keep the thresholds' type tied to the signal, so `copy` only covers
  * the fields that don't depend on it. To change the signal (and therefore the thresholds), build a new `Alert`.
  */
final class Alert(
    val id: String,
    val description: String,
    val signal: Signal,
    val window: FiniteDuration,
    val critical: signal.Threshold,
    val warning: Option[signal.Threshold] = None,
    val comparator: Comparator = Comparator.Above,
    val minEvents: Option[Long] = None,
    val pendingFor: Option[FiniteDuration] = None,
    val labels: Map[String, String] = Map.empty
):
  require(window.toMillis > 0, s"$id: window must be positive")
  require(minEvents.forall(_ > 0), s"$id: minEvents must be positive")

  private def fields: List[Any] =
    List(id, description, signal, window, critical, warning, comparator, minEvents, pendingFor, labels)

  override def equals(that: Any): Boolean = that match
    case a: Alert => fields == a.fields
    case _        => false

  override def hashCode: Int     = fields.hashCode
  override def toString: String  = fields.mkString("Alert(", ", ", ")")

  def copy(
      id: String = id,
      description: String = description,
      window: FiniteDuration = window,
      comparator: Comparator = comparator,
      minEvents: Option[Long] = minEvents,
      pendingFor: Option[FiniteDuration] = pendingFor,
      labels: Map[String, String] = labels
  ): Alert =
    Alert(id, description, signal, window, critical, warning, comparator, minEvents, pendingFor, labels)

  /** Thresholds in the signal's own scale (ratios as fractions in `[0, 1]`), warning first. */
  def thresholds: List[(Severity, Double)] =
    (warning.map(Severity.Warning -> _).toList :+ (Severity.Critical -> critical)).map((sev, t) => sev -> signal.scale(t))

object Alert:
  def apply(
      id: String,
      description: String,
      signal: Signal,
      window: FiniteDuration,
      critical: signal.Threshold,
      warning: Option[signal.Threshold] = None,
      comparator: Comparator = Comparator.Above,
      minEvents: Option[Long] = None,
      pendingFor: Option[FiniteDuration] = None,
      labels: Map[String, String] = Map.empty
  ): Alert =
    new Alert(id, description, signal, window, critical, warning, comparator, minEvents, pendingFor, labels)

/** Renders a group of alerts to a backend-specific artifact. */
trait AlertRenderer[Out]:
  def render(group: String, alerts: List[Alert]): Out
