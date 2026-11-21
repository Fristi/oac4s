package oac4s.alerts

import oac4s.Label
import scala.concurrent.duration.{Duration, FiniteDuration}

/** Signals live in the `signal` module, shared with dashboards. */
export oac4s.signal.Signal

enum Severity:
  case Warning, Critical

enum Comparator:
  case Above, Below

/** What a backend does with a group that has no data in the window, i.e. fewer than `max(1, minEvents)` base
  * events. Mirrors Datadog's `on_missing_data`.
  */
enum OnMissingData:
  /** Counts evaluate as zero; other signals keep their last state. */
  case Default

  /** The group shows as no data, without notifying where the backend can tell the two apart. */
  case ShowNoData

  /** The group shows as no data, and notifies. */
  case NotifyNoData

  /** The group resolves. */
  case Resolve

/** Backend-neutral alert definition, with one case per kind of signal. Each case sets its threshold type (a raw
  * count, a [[Percent]], or a value in the metric's unit) and only has the options that make sense for it.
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

  /** Labels to evaluate separately: one alert instance per combination of their values. Labels of the signal's
    * metric, or (for [[Alert.Expr]] across metrics) shared label keys every metric declares.
    */
  def groupBy: List[Signal.GroupBy]

  /** What happens to a group without data, see [[OnMissingData]]. */
  def onMissingData: OnMissingData

  /** Fewer base events than this in the window means no data (always at least 1, except for counts). */
  def minEvents: Option[Long]

  final def groupKeys: List[String] = groupBy.map(Signal.key)

  /** Every group the alert can have: the cross product of the grouping labels' closed value sets. A single empty
    * group when ungrouped. `None` when grouped by an open label: only observed groups exist.
    */
  final def expectedGroups: Option[List[Map[String, String]]] = Signal.expectedGroups(groupBy)

  /** Thresholds in the signal's own scale (ratios as fractions in `[0, 1]`), warning first. */
  def thresholds: List[(Severity, Double)]

object Alert:
  /** At most this many [[Alert.expectedGroups]]: backends without a list of reporting groups (Prometheus) spell them
    * out in the query.
    */
  val MaxGroups = 1000

  /** Fires when the number of matching events in the window crosses the threshold. A group without events counts as
    * zero under [[OnMissingData.Default]].
    */
  final case class Count private (
      id: String,
      description: String,
      signal: Signal.Count[?],
      window: FiniteDuration,
      critical: Double,
      warning: Option[Double],
      comparator: Comparator,
      pendingFor: Option[FiniteDuration],
      labels: Map[String, String],
      groupBy: List[Label[?, ?]],
      onMissingData: OnMissingData
  ) extends Alert:
    def minEvents: Option[Long] = None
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
        labels: Map[String, String] = Map.empty,
        groupBy: List[Label[?, ?]] = Nil,
        onMissingData: OnMissingData = OnMissingData.Default
    ): Either[String, Count] =
      validated(id, common(id, window, pendingFor) ++ finite(critical :: warning.toList) ++ grouping(signal, groupBy, onMissingData))(
        new Count(id, description, signal, window, critical, warning, comparator, pendingFor, labels, groupBy, onMissingData)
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
        labels: Map[String, String] = Map.empty,
        groupBy: List[Label[?, ?]] = Nil,
        onMissingData: OnMissingData = OnMissingData.Default
    ): Count =
      orThrow(from(id, description, signal, window, critical, warning, comparator, pendingFor, labels, groupBy, onMissingData))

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
      labels: Map[String, String],
      groupBy: List[Label[?, ?]],
      onMissingData: OnMissingData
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
        labels: Map[String, String] = Map.empty,
        groupBy: List[Label[?, ?]] = Nil,
        onMissingData: OnMissingData = OnMissingData.Resolve
    ): Either[String, Ratio] =
      validated(id, common(id, window, pendingFor) ++ minEventsErrors(minEvents) ++ signal.validate ++ grouping(signal, groupBy, onMissingData))(
        new Ratio(id, description, signal, window, critical, warning, comparator, minEvents, pendingFor, labels, groupBy, onMissingData)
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
        labels: Map[String, String] = Map.empty,
        groupBy: List[Label[?, ?]] = Nil,
        onMissingData: OnMissingData = OnMissingData.Resolve
    ): Ratio =
      orThrow(from(id, description, signal, window, critical, warning, comparator, minEvents, pendingFor, labels, groupBy, onMissingData))

  /** Fires when a statistic of a histogram's observations (a quantile, the mean or the max) crosses the threshold.
    * Thresholds are given in the histogram's own type and converted like recorded values, e.g. `Milliseconds(500)`
    * on a histogram recorded in seconds. Windows without observations have no value and never fire; `minEvents`
    * raises that cutoff, since quantiles of a handful of observations are noisy.
    *
    * On [[Signal.Max]], thresholds must be bucket bounds of the histogram and the comparator `Above`: "the max is
    * above `b`" is then exactly "some observation is above `b`", which every backend can evaluate, including those
    * that only keep bucket counts.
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
      labels: Map[String, String],
      groupBy: List[Label[?, ?]],
      onMissingData: OnMissingData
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
        labels: Map[String, String] = Map.empty,
        groupBy: List[Label[?, ?]] = Nil,
        onMissingData: OnMissingData = OnMissingData.Resolve
    ): Either[String, Measure] =
      val toDouble = signal.metric.kind.toDouble
      val crit     = toDouble(critical)
      val warn     = warning.map(toDouble)
      val maxErrors = signal match
        case Signal.Max(h, _) =>
          Option.when(comparator != Comparator.Above)("max alerts only support Comparator.Above").toList ++
            (crit :: warn.toList).collect {
              case t if !h.bounds.contains(t) =>
                s"max threshold $t is not a bucket boundary of ${h.name} (${h.bounds.mkString(", ")})"
            }
        case _ => Nil
      val errors = common(id, window, pendingFor) ++ finite(crit :: warn.toList) ++ signal.validate ++
        minEventsErrors(minEvents) ++ maxErrors ++ grouping(signal, groupBy, onMissingData)
      validated(id, errors)(
        new Measure(id, description, signal, window, crit, warn, comparator, minEvents, pendingFor, labels, groupBy, onMissingData)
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
        labels: Map[String, String] = Map.empty,
        groupBy: List[Label[?, ?]] = Nil,
        onMissingData: OnMissingData = OnMissingData.Resolve
    ): Measure =
      orThrow(from(id, description, signal, window, critical, warning, comparator, minEvents, pendingFor, labels, groupBy, onMissingData))

  /** Fires when a statistic of a gauge's or up-down counter's value ([[Signal.Last]], [[Signal.AvgOverTime]],
    * [[Signal.MaxOverTime]], [[Signal.MinOverTime]]) crosses the threshold. Thresholds are given in the metric's own
    * type and converted like recorded values, e.g. `Celsius(90)` on a gauge recorded in kelvin. A group has data once
    * one of its series has a value; backends keep exporting the last value, so it doesn't go missing again.
    */
  final case class Level private (
      id: String,
      description: String,
      signal: Signal.Level[?],
      window: FiniteDuration,
      critical: Double,
      warning: Option[Double],
      comparator: Comparator,
      pendingFor: Option[FiniteDuration],
      labels: Map[String, String],
      groupBy: List[Label[?, ?]],
      onMissingData: OnMissingData
  ) extends Alert:
    def minEvents: Option[Long] = None
    def thresholds: List[(Severity, Double)] =
      warning.map(Severity.Warning -> _).toList :+ (Severity.Critical -> critical)

  object Level:
    def from[A](
        id: String,
        description: String,
        signal: Signal.Level[A],
        window: FiniteDuration,
        critical: A,
        warning: Option[A] = None,
        comparator: Comparator = Comparator.Above,
        pendingFor: Option[FiniteDuration] = None,
        labels: Map[String, String] = Map.empty,
        groupBy: List[Label[?, ?]] = Nil,
        onMissingData: OnMissingData = OnMissingData.Resolve
    ): Either[String, Level] =
      val toDouble = signal.metric.kind.toDouble
      val crit     = toDouble(critical)
      val warn     = warning.map(toDouble)
      val errors   = common(id, window, pendingFor) ++ finite(crit :: warn.toList) ++ signal.validate ++ grouping(signal, groupBy, onMissingData)
      validated(id, errors)(
        new Level(id, description, signal, window, crit, warn, comparator, pendingFor, labels, groupBy, onMissingData)
      )

    /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
    def unsafeFrom[A](
        id: String,
        description: String,
        signal: Signal.Level[A],
        window: FiniteDuration,
        critical: A,
        warning: Option[A] = None,
        comparator: Comparator = Comparator.Above,
        pendingFor: Option[FiniteDuration] = None,
        labels: Map[String, String] = Map.empty,
        groupBy: List[Label[?, ?]] = Nil,
        onMissingData: OnMissingData = OnMissingData.Resolve
    ): Level =
      orThrow(from(id, description, signal, window, critical, warning, comparator, pendingFor, labels, groupBy, onMissingData))

  /** Fires when a composite signal (arithmetic, functions and time shifts over one or more metrics, see [[Signal]])
    * crosses the threshold. Thresholds are in the expression's own scale. Group by labels of the signal's metric or,
    * across metrics, by shared label keys every metric declares. A group has data when every leaf of the signal has
    * base data in its window: events, or a value for gauges and up-down counters.
    *
    * Single signals have dedicated cases ([[Count]], [[Ratio]], [[Measure]], [[Level]]) and are rejected here, except
    * [[Signal.Sum]].
    */
  final case class Expr private (
      id: String,
      description: String,
      signal: Signal,
      window: FiniteDuration,
      critical: Double,
      warning: Option[Double],
      comparator: Comparator,
      pendingFor: Option[FiniteDuration],
      labels: Map[String, String],
      groupBy: List[Signal.GroupBy],
      onMissingData: OnMissingData
  ) extends Alert:
    def minEvents: Option[Long] = None
    def thresholds: List[(Severity, Double)] =
      warning.map(Severity.Warning -> _).toList :+ (Severity.Critical -> critical)

  object Expr:
    def from(
        id: String,
        description: String,
        signal: Signal,
        window: FiniteDuration,
        critical: Double,
        warning: Option[Double] = None,
        comparator: Comparator = Comparator.Above,
        pendingFor: Option[FiniteDuration] = None,
        labels: Map[String, String] = Map.empty,
        groupBy: List[Signal.GroupBy] = Nil,
        onMissingData: OnMissingData = OnMissingData.Resolve
    ): Either[String, Expr] =
      val shape = signal match
        case _: Signal.Count[?] | _: Signal.Fraction | _: Signal.Measure[?] | _: Signal.Level[?] =>
          List("use Alert.Count, Alert.Ratio, Alert.Measure or Alert.Level for a single signal")
        case _ if signal.leaves.isEmpty => List("the signal needs at least one metric")
        case _                          => Nil
      val open   = groupBy.filter(g => Signal.values(g).isEmpty).map(Signal.key)
      val orZero = Option.when(open.nonEmpty && signal.usesOrZero)(
        s"orZero needs closed groupBy labels to fill, ${open.map(k => s"'$k'").mkString(", ")} ${if open.sizeIs > 1 then "are" else "is"} open"
      )
      val errors = common(id, window, pendingFor) ++ finite(critical :: warning.toList) ++ shape ++ signal.validate ++
        grouping(signal, groupBy, onMissingData) ++ orZero
      validated(id, errors)(
        new Expr(id, description, signal, window, critical, warning, comparator, pendingFor, labels, groupBy, onMissingData)
      )

    /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
    def unsafeFrom(
        id: String,
        description: String,
        signal: Signal,
        window: FiniteDuration,
        critical: Double,
        warning: Option[Double] = None,
        comparator: Comparator = Comparator.Above,
        pendingFor: Option[FiniteDuration] = None,
        labels: Map[String, String] = Map.empty,
        groupBy: List[Signal.GroupBy] = Nil,
        onMissingData: OnMissingData = OnMissingData.Resolve
    ): Expr =
      orThrow(from(id, description, signal, window, critical, warning, comparator, pendingFor, labels, groupBy, onMissingData))

  private def finite(ts: List[Double]): List[String] =
    ts.collect { case t if !java.lang.Double.isFinite(t) => s"thresholds must be finite, got $t" }

  private def minEventsErrors(minEvents: Option[Long]): List[String] =
    minEvents.collect { case n if n <= 0 => s"minEvents must be positive, got $n" }.toList

  private def grouping(signal: Signal, groupBy: List[Signal.GroupBy], onMissingData: OnMissingData): List[String] =
    val names   = signal.metrics.map(_.name).mkString(", ")
    val foreign = groupBy.filterNot(signal.groupable).map {
      case l: Label[?, ?] if signal.metrics.sizeIs > 1 =>
        s"groupBy label '${l.key}' belongs to one metric; group $names by a shared LabelKey"
      case g => s"groupBy label '${Signal.key(g)}' is not a label of $names"
    }
    val dupes   = groupBy.groupBy(Signal.key).collect { case (k, ls) if ls.size > 1 => s"groupBy label '$k' is listed twice" }
    val open    = groupBy.filter(g => Signal.values(g).isEmpty).map(Signal.key)
    val groups  = groupBy.flatMap(Signal.values).map(vs => BigInt(vs.size)).product
    val tooMany = Option.when(groups > MaxGroups)(s"groupBy expands to $groups groups, at most $MaxGroups are supported")
    // A group of an open label that never reported can't be told apart from one that doesn't exist.
    val noData  = Option.when(open.nonEmpty && (onMissingData == OnMissingData.NotifyNoData || onMissingData == OnMissingData.ShowNoData))(
      s"onMissingData $onMissingData needs closed groupBy labels, ${open.map(k => s"'$k'").mkString(", ")} ${if open.sizeIs > 1 then "are" else "is"} open"
    )
    foreign ++ dupes ++ tooMany ++ noData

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
