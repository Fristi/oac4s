package oac4s.signal

import oac4s.{EventDef, HistogramDef, Label, LabelKey, LevelDef, MetricDef}
import oac4s.filter.Filter
import scala.concurrent.duration.{Duration, FiniteDuration}

/** What is being measured over a window: the query part shared by alerts and dashboards.
  *
  * Leaves ([[Signal.Leaf]]) measure one metric and are only built via the factories on [[Signal$ Signal]], which tie
  * the filters to the labels of the given metric. On a counter, events are increments. On a histogram, events are
  * observations (its `_count`), so [[Signal.count]] and [[Signal.ratio]] work on both. [[Signal.quantile]],
  * [[Signal.mean]], [[Signal.max]], [[Signal.sum]] and [[Signal.fractionAbove]] are histogram-only. Gauges and up-down
  * counters have values instead of events: [[Signal.last]], [[Signal.avgOverTime]], [[Signal.maxOverTime]] and
  * [[Signal.minOverTime]] measure them within the window.
  *
  * Signals compose with functions every backend supports the same way (PromQL and Datadog):
  * {{{
  * Signal.count(Errors)(Filter.All()) / Signal.count(Requests)(Filter.All())  // across metrics, matched by group
  * Signal.ratio(Jobs)(Filter.All(), failed) * 100
  * Signal.count(Jobs)(Filter.All()).shifted(7.days)                            // the same window a week ago
  * Signal.perMinute(Signal.count(Jobs)(Filter.All()))
  * (a - b).abs.clampMax(10)
  * }}}
  *
  * Semantics of composites:
  *   - every leaf is computed per group (summed by the grouping labels), without the implicit zero of a standalone
  *     count: a leaf whose series don't exist (in the group) has no value, use [[orZero]] to default it to zero;
  *   - an operator has a value only where all its operands have one (PromQL's binary operator matching);
  *   - division by zero and non-finite results (e.g. `log10` of 0) have no value;
  *   - a group has data when every leaf (except those under [[orZero]]) has base data in its window: a base event for
  *     counters and histograms, a value for gauges and up-down counters.
  *
  * Deliberately not offered, since backends disagree: re-aggregation across groups (avg/min/max by), top-k, set and
  * comparison operators between signals, smoothing, forecasts and anomaly detection.
  */
sealed trait Signal:
  /** The phantom type of the metric's labels (the singleton type of the leaf's metric; `Nothing` for composites). */
  type Metric

  /** The leaves measuring a metric, left to right. Empty for constants. */
  def leaves: List[Signal.Leaf]

  /** The leaves a group needs base data of (events, or values of a level) to have data, with the time shift each is evaluated at: every leaf
    * except those under [[orZero]], which default to zero instead.
    */
  final def bases: List[Signal.Base] =
    def go(s: Signal, shift: FiniteDuration): List[Signal.Base] = s match
      case l: Signal.Leaf          => List(Signal.Base(l.metric, l.baseFilter, shift))
      case Signal.Const(_)         => Nil
      case Signal.Binary(_, a, b)  => go(a, shift) ++ go(b, shift)
      case Signal.Apply(Signal.Fn.OrZero, _) => Nil
      case Signal.Apply(_, a)      => go(a, shift)
      case Signal.Per(c, _)        => go(c, shift)
      case Signal.Shift(a, by)     => go(a, shift + by)
    go(this, Duration.Zero)

  /** Distinct metrics of the leaves. */
  final def metrics: List[MetricDef[?]] =
    leaves.map(_.metric).foldLeft(List.empty[MetricDef[?]])((acc, m) => if acc.exists(_ eq m) then acc else acc :+ m)

  /** Whether the signal can be kept apart by `g`: every leaf's metric declares that label. A [[Label]] only works when
    * all leaves are on its metric; a shared [[LabelKey]] works across metrics.
    */
  final def groupable(g: Signal.GroupBy): Boolean =
    leaves.nonEmpty && (g match
      case l: Label[?, ?] => leaves.forall(_.metric.labels.exists(_ eq l))
      case k: LabelKey[?] => leaves.forall(_.metric.labels.exists(_.shared.exists(_ eq k))))

  /** Problems that make the signal unusable, e.g. a quantile outside `(0, 1)`. Empty when valid. */
  final def validate: List[String] = this match
    case Signal.Quantile(_, _, q) if !(q > 0 && q < 1) => List(s"quantile must be in (0, 1), got $q")
    case Signal.FractionAbove(h, _, b) if !h.bounds.contains(b) =>
      List(s"bound $b is not a bucket boundary of ${h.name} (${h.bounds.mkString(", ")})")
    case _: Signal.Leaf => Nil
    case Signal.Const(k) => Signal.finite(k, "constant")
    case Signal.Binary(_, a, b) => a.validate ++ b.validate
    case Signal.Apply(fn, a) =>
      val arg = fn match
        case Signal.Fn.ClampMin(k) => Signal.finite(k, "clamp_min bound")
        case Signal.Fn.ClampMax(k) => Signal.finite(k, "clamp_max bound")
        case _                     => Nil
      arg ++ a.validate
    case Signal.Per(c, unit) =>
      Option.when(unit.toMillis <= 0 || unit.toMillis % 1000 != 0)(s"per unit must be whole seconds, got $unit").toList ++ c.validate
    case Signal.Shift(a, by) =>
      Option.when(by.toMillis <= 0 || by.toMillis % 1000 != 0)(s"shift must be positive whole seconds, got $by").toList ++ a.validate

  final def +(that: Signal): Signal = Signal.Binary(Signal.BinOp.Add, this, that)
  final def -(that: Signal): Signal = Signal.Binary(Signal.BinOp.Sub, this, that)
  final def *(that: Signal): Signal = Signal.Binary(Signal.BinOp.Mul, this, that)
  final def /(that: Signal): Signal = Signal.Binary(Signal.BinOp.Div, this, that)
  final def +(k: Double): Signal    = this + Signal.const(k)
  final def -(k: Double): Signal    = this - Signal.const(k)
  final def *(k: Double): Signal    = this * Signal.const(k)
  final def /(k: Double): Signal    = this / Signal.const(k)

  final def abs: Signal                 = Signal.Apply(Signal.Fn.Abs, this)
  final def log2: Signal                = Signal.Apply(Signal.Fn.Log2, this)
  final def log10: Signal               = Signal.Apply(Signal.Fn.Log10, this)
  final def clampMin(k: Double): Signal = Signal.Apply(Signal.Fn.ClampMin(k), this)
  final def clampMax(k: Double): Signal = Signal.Apply(Signal.Fn.ClampMax(k), this)

  /** Whether some part is under [[orZero]], which needs every group spelled out: closed grouping labels. */
  final def usesOrZero: Boolean = this match
    case Signal.Apply(Signal.Fn.OrZero, _) => true
    case Signal.Apply(_, a)                => a.usesOrZero
    case Signal.Binary(_, a, b)            => a.usesOrZero || b.usesOrZero
    case Signal.Shift(a, _)                => a.usesOrZero
    case _                                 => false

  /** Zero wherever the signal has no value (in every group the query evaluates). */
  final def orZero: Signal = Signal.Apply(Signal.Fn.OrZero, this)

  /** The signal as it was `by` ago (PromQL `offset`, Datadog `timeshift`). */
  final def shifted(by: FiniteDuration): Signal = Signal.Shift(this, by)

object Signal:
  /** Something a signal can be kept apart by: a label of its (single) metric, or a shared label key. */
  type GroupBy = Label[?, ?] | LabelKey[?]

  def key(g: GroupBy): String = g match
    case l: Label[?, ?] => l.key
    case k: LabelKey[?] => k.key

  /** Encoded values `g` can take; `None` for an open label. */
  def values(g: GroupBy): Option[List[String]] = g match
    case l: Label[?, ?] => l.codec.encodedValues
    case k: LabelKey[?] => k.codec.encodedValues

  /** Every group of `by`: the cross product of the value sets. A single empty group when `by` is empty. `None` if
    * a label is open: its groups are only known once observed.
    */
  def expectedGroups(by: List[GroupBy]): Option[List[Map[String, String]]] =
    by.foldLeft(Option(List(Map.empty[String, String]))) { (acc, g) =>
      for ms <- acc; vs <- values(g) yield for m <- ms; v <- vs yield m + (key(g) -> v)
    }

  /** The base data of a leaf (events, or values of a level metric), evaluated `shift` in the past. */
  final case class Base(metric: MetricDef[?], filter: Filter[?], shift: FiniteDuration)

  /** A signal over one metric. */
  sealed trait Leaf extends Signal:
    def metric: MetricDef[?]

    /** Selects the base data: the events or values the leaf needs to have a value. */
    def baseFilter: Filter[?]

    final def leaves: List[Leaf] = List(this)

  /** A fraction of a set of base events, in `[0, 1]`. */
  sealed trait Fraction extends Leaf:
    def metric: EventDef[?]

    /** Selects the base events (the denominator). */
    def base: Filter[?]
    final def baseFilter: Filter[?] = base

  /** A statistic of a histogram's observations in the histogram's own unit. */
  sealed trait Measure[A] extends Leaf:
    def metric: HistogramDef[A]
    def filter: Filter[?]
    final def baseFilter: Filter[?] = filter

  /** Number of events of `metric` matching `filter` within the window; no data counts as zero. */
  final case class Count[M] private[Signal] (metric: EventDef[?], filter: Filter[M]) extends Leaf:
    type Metric = M
    def baseFilter: Filter[?] = filter

  /** Fraction of `base` events that also match `subset`: count(base && subset) / count(base). */
  final case class Ratio[M] private[Signal] (metric: EventDef[?], base: Filter[M], subset: Filter[M])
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

  /** Sum of the observations matching `filter` within the window (e.g. bytes transferred), in the histogram's unit.
    * No value where the histogram's series don't exist.
    */
  final case class Sum[M, A] private[Signal] (metric: HistogramDef[A], filter: Filter[M]) extends Leaf:
    type Metric = M
    def baseFilter: Filter[?] = filter

  /** A statistic of a gauge's or up-down counter's value within the window, in the metric's own unit. Each one
    * combines series the one way PromQL (per series, then across) and Datadog (across, then over time) agree on, so
    * keep series apart with a group-by where their total is not what you want.
    */
  sealed trait Level[A] extends Leaf:
    def metric: LevelDef[A]
    def filter: Filter[?]
    final def baseFilter: Filter[?] = filter

  /** Sum over the matching series of each series' latest value in the window. */
  final case class Last[M, A] private[Signal] (metric: LevelDef[A], filter: Filter[M]) extends Level[A]:
    type Metric = M

  /** Sum over the matching series of each series' average value in the window. */
  final case class AvgOverTime[M, A] private[Signal] (metric: LevelDef[A], filter: Filter[M]) extends Level[A]:
    type Metric = M

  /** Largest value any matching series had in the window. */
  final case class MaxOverTime[M, A] private[Signal] (metric: LevelDef[A], filter: Filter[M]) extends Level[A]:
    type Metric = M

  /** Smallest value any matching series had in the window. */
  final case class MinOverTime[M, A] private[Signal] (metric: LevelDef[A], filter: Filter[M]) extends Level[A]:
    type Metric = M

  /** A number. */
  final case class Const private[Signal] (value: Double) extends Signal:
    type Metric = Nothing
    def leaves: List[Leaf] = Nil

  enum BinOp(val symbol: String):
    case Add extends BinOp("+")
    case Sub extends BinOp("-")
    case Mul extends BinOp("*")
    case Div extends BinOp("/")

    /** The result, `None` for division by zero and non-finite results. */
    def apply(a: Double, b: Double): Option[Double] =
      val r = this match
        case Add => a + b
        case Sub => a - b
        case Mul => a * b
        case Div => if b == 0 then Double.NaN else a / b
      Option.when(java.lang.Double.isFinite(r))(r)

  /** `left op right`, matched by group. */
  final case class Binary private[Signal] (op: BinOp, left: Signal, right: Signal) extends Signal:
    type Metric = Nothing
    def leaves: List[Leaf] = left.leaves ++ right.leaves

  enum Fn:
    case Abs, Log2, Log10, OrZero
    case ClampMin(k: Double)
    case ClampMax(k: Double)

    /** The result for `a`, `None` when non-finite. [[OrZero]] is the identity here. */
    def apply(a: Double): Option[Double] =
      val r = this match
        case Abs         => math.abs(a)
        case Log2        => math.log(a) / math.log(2)
        case Log10       => math.log10(a)
        case OrZero      => a
        case ClampMin(k) => math.max(a, k)
        case ClampMax(k) => math.min(a, k)
      Option.when(java.lang.Double.isFinite(r))(r)

  /** A function of one signal. */
  final case class Apply private[Signal] (fn: Fn, arg: Signal) extends Signal:
    type Metric = Nothing
    def leaves: List[Leaf] = arg.leaves

  /** Events of `count` per `unit` (e.g. per second), averaged over the window. */
  final case class Per private[Signal] (count: Count[?], unit: FiniteDuration) extends Signal:
    type Metric = Nothing
    def leaves: List[Leaf] = count.leaves

  /** `signal` as it was `by` ago. */
  final case class Shift private[Signal] (signal: Signal, by: FiniteDuration) extends Signal:
    type Metric = Nothing
    def leaves: List[Leaf] = signal.leaves

  private def finite(k: Double, what: String): List[String] =
    Option.unless(java.lang.Double.isFinite(k))(s"$what must be finite, got $k").toList

  def count(metric: EventDef[?])(filter: Filter[metric.type]): Count[metric.type] =
    new Count(metric, filter)

  def ratio(metric: EventDef[?])(base: Filter[metric.type], subset: Filter[metric.type]): Ratio[metric.type] =
    new Ratio(metric, base, subset)

  def quantile[A](metric: HistogramDef[A])(q: Double, filter: Filter[metric.type]): Quantile[metric.type, A] =
    new Quantile(metric, filter, q)

  def mean[A](metric: HistogramDef[A])(filter: Filter[metric.type]): Mean[metric.type, A] =
    new Mean(metric, filter)

  def max[A](metric: HistogramDef[A])(filter: Filter[metric.type]): Max[metric.type, A] =
    new Max(metric, filter)

  def sum[A](metric: HistogramDef[A])(filter: Filter[metric.type]): Sum[metric.type, A] =
    new Sum(metric, filter)

  def fractionAbove[A](metric: HistogramDef[A])(bound: A, filter: Filter[metric.type]): FractionAbove[metric.type] =
    new FractionAbove(metric, filter, metric.kind.toDouble(bound))

  def last[A](metric: LevelDef[A])(filter: Filter[metric.type]): Last[metric.type, A] =
    new Last(metric, filter)

  def avgOverTime[A](metric: LevelDef[A])(filter: Filter[metric.type]): AvgOverTime[metric.type, A] =
    new AvgOverTime(metric, filter)

  def maxOverTime[A](metric: LevelDef[A])(filter: Filter[metric.type]): MaxOverTime[metric.type, A] =
    new MaxOverTime(metric, filter)

  def minOverTime[A](metric: LevelDef[A])(filter: Filter[metric.type]): MinOverTime[metric.type, A] =
    new MinOverTime(metric, filter)

  def const(value: Double): Const = new Const(value)

  /** Events of `count` per `unit`. */
  def per(count: Count[?], unit: FiniteDuration): Per = new Per(count, unit)

  def perSecond(count: Count[?]): Per = per(count, Duration(1, "s"))
  def perMinute(count: Count[?]): Per = per(count, Duration(1, "min"))
  def perHour(count: Count[?]): Per   = per(count, Duration(1, "h"))
