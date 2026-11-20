package oac4s.alerts.testkit

import oac4s.{CounterDef, EventDef, GaugeDef, HistogramDef, LevelDef, UpDownCounterDef}
import oac4s.alerts.*
import oac4s.filter.*
import scala.concurrent.duration.{Duration, FiniteDuration}

/** A sample recorded at time `at`: a change (`delta`) of a counter, histogram series or up-down counter, or the
  * new value of a gauge.
  */
final case class Sample(at: FiniteDuration, delta: Double)

/** Identity of a time series: metric name plus its label set. */
final case class SeriesKey(metric: String, labels: Map[String, String])

/** The series of one group: those whose `keys` labels have exactly the group's values (absent where the group has
  * none). [[Group.All]] selects every series.
  */
final case class Group(keys: List[String], values: Map[String, String]):
  def contains(labels: Map[String, String]): Boolean = keys.forall(k => labels.get(k) == values.get(k))

object Group:
  val All: Group = Group(Nil, Map.empty)

  /** The group a series with `labels` belongs to: its values of `keys`, where present. */
  def of(keys: List[String], labels: Map[String, String]): Map[String, String] =
    keys.flatMap(k => labels.get(k).map(k -> _)).toMap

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
  *   - `Quantile` follows Prometheus' `histogram_quantile` over the definition's buckets; `Max` is
  *     `histogram_quantile(1, ...)`, the upper bound of the highest bucket with observations
  *   - an alert on `Max` above a bucket bound `b` fires when some observation is above `b`
  *   - a group has data when it has at least `max(1, minEvents)` base events in the window; for composites, when
  *     every leaf has them in its (shifted) window
  *   - inside composites, a count or sum has a value where its series exist (were ever recorded), even if 0
  *   - operators have a value only where both sides do; division by zero and non-finite results have none
  *   - `Shift(s, d)` is `s` evaluated at `at - d`; `Per(c, u)` is `c / window * u`
  *   - a gauge series holds its last value, an up-down counter series the sum of its deltas, from its first record
  *     on: level series never go stale, and have data once they exist
  *   - `Last` and `AvgOverTime` sum the per-series statistic (time-weighted mean, from the series' first record);
  *     `MaxOverTime` and `MinOverTime` take the extreme over all series, including the value carried into the window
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
  def eventsName(metric: EventDef[?]): String = metric match
    case c: CounterDef[?]   => c.name
    case h: HistogramDef[?] => s"${h.name}_count"

  private def selected(series: Series, name: String, filter: Filter[?], group: Group, extra: Map[String, String]) =
    series.iterator.filter { (k, _) =>
      k.metric == name && matches(filter, k.labels) && group.contains(k.labels) &&
      extra.forall((ek, ev) => k.labels.get(ek).contains(ev))
    }

  private def inWindow(samples: Vector[Sample], window: FiniteDuration, at: FiniteDuration) =
    samples.iterator.collect { case Sample(t, d) if t > at - window && t <= at => d }

  /** Exact increase of the series named `name` that match `filter`, `group` (and `extra` labels, e.g. `le`). */
  def increase(
      series: Series,
      name: String,
      filter: Filter[?],
      window: FiniteDuration,
      at: FiniteDuration,
      extra: Map[String, String] = Map.empty,
      group: Group = Group.All
  ): Double =
    selected(series, name, filter, group, extra).flatMap((_, s) => inWindow(s, window, at)).sum

  /** Number of events of `metric` matching `filter` within the window. */
  def increase(series: Series, metric: EventDef[?], filter: Filter[?], window: FiniteDuration, at: FiniteDuration): Double =
    increase(series, eventsName(metric), filter, window, at)

  def events(series: Series, metric: EventDef[?], filter: Filter[?], window: FiniteDuration, at: FiniteDuration, group: Group): Double =
    increase(series, eventsName(metric), filter, window, at, group = group)

  /** Cumulative bucket counts of `h` within the window, by upper bound, ending with `+Inf`. */
  def buckets(
      series: Series,
      h: HistogramDef[?],
      filter: Filter[?],
      window: FiniteDuration,
      at: FiniteDuration,
      group: Group = Group.All
  ): Vector[(Double, Double)] =
    def bucket(le: String) = increase(series, s"${h.name}_bucket", filter, window, at, Map("le" -> le), group)
    h.bounds.map(b => b -> bucket(TestHistogramAlgebra.le(b))) :+ (Double.PositiveInfinity -> bucket(TestHistogramAlgebra.Inf))

  /** Observations of `h` matching `filter` greater than the bucket bound `bound`. */
  def exceeding(series: Series, h: HistogramDef[?], filter: Filter[?], bound: Double, window: FiniteDuration, at: FiniteDuration, group: Group): Double =
    events(series, h, filter, window, at, group) -
      increase(series, s"${h.name}_bucket", filter, window, at, Map("le" -> TestHistogramAlgebra.le(bound)), group)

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

  /** Whether a series named `name` matching `filter` and `group` had a sample by `at`: Prometheus then has the
    * series, even if it didn't change within the window.
    */
  def exists(series: Series, name: String, filter: Filter[?], at: FiniteDuration, group: Group): Boolean =
    selected(series, name, filter, group, Map.empty).exists((_, s) => s.headOption.exists(_.at <= at))

  /** Value of `s` over the window ending at `at`. A standalone count is 0 without data; see [[Signal]] for the
    * semantics of composites.
    */
  def signal(s: Signal, series: Series, window: FiniteDuration, at: FiniteDuration, group: Group = Group.All): Option[Double] =
    s match
      case Signal.Count(m, f) => Some(events(series, m, f, window, at, group))
      case _                  => value(s, series, window, at, group)

  private def value(s: Signal, series: Series, window: FiniteDuration, at: FiniteDuration, group: Group): Option[Double] =
    def observations(h: HistogramDef[?], f: Filter[?]) = events(series, h, f, window, at, group)
    s match
      case Signal.Count(m, f) =>
        Option.when(exists(series, eventsName(m), f, at, group))(events(series, m, f, window, at, group))
      case Signal.Sum(h, f) =>
        Option.when(exists(series, s"${h.name}_sum", f, at, group))(increase(series, s"${h.name}_sum", f, window, at, group = group))
      case Signal.Ratio(m, base, subset) =>
        val b = events(series, m, base, window, at, group)
        Option.when(b > 0)(events(series, m, base && subset, window, at, group) / b)
      case Signal.FractionAbove(h, f, bound) =>
        val n = observations(h, f)
        Option.when(n > 0)(exceeding(series, h, f, bound, window, at, group) / n)
      case Signal.Quantile(h, f, q) =>
        histogramQuantile(q, buckets(series, h, f, window, at, group))
      case Signal.Max(h, f) =>
        histogramQuantile(1.0, buckets(series, h, f, window, at, group))
      case Signal.Mean(h, f) =>
        val n = observations(h, f)
        Option.when(n > 0)(increase(series, s"${h.name}_sum", f, window, at, group = group) / n)
      case l: Signal.Level[?] => level(l, series, window, at, group)
      case Signal.Const(k) => Some(k)
      case Signal.Binary(op, a, b) =>
        for x <- value(a, series, window, at, group); y <- value(b, series, window, at, group); r <- op(x, y) yield r
      case Signal.Apply(Signal.Fn.OrZero, a) => value(a, series, window, at, group).orElse(Some(0.0))
      case Signal.Apply(fn, a)               => value(a, series, window, at, group).flatMap(fn(_))
      case Signal.Per(c, unit) =>
        value(c, series, window, at, group).map(_ / window.toNanos.toDouble * unit.toNanos.toDouble)
      case Signal.Shift(a, by) => value(a, series, window, at - by, group)

  /** Base data of `b` in its (shifted) window: the number of base events, or for a level metric the number of
    * series with a value.
    */
  def baseData(series: Series, b: Signal.Base, window: FiniteDuration, at: FiniteDuration, group: Group): Double =
    b.metric match
      case e: EventDef[?] => events(series, e, b.filter, window, at - b.shift, group)
      case l: LevelDef[?] => levelSeries(series, l, b.filter, at - b.shift, group).size.toDouble

  /** Groups (values of `keys`) where some leaf of `s` has base data in its window. */
  def observedGroups(s: Signal, keys: List[String], series: Series, window: FiniteDuration, at: FiniteDuration): Set[Map[String, String]] =
    s.bases.iterator.flatMap { b =>
      val keysWithData = b.metric match
        case e: EventDef[?] =>
          selected(series, eventsName(e), b.filter, Group.All, Map.empty)
            .collect { case (k, samples) if inWindow(samples, window, at - b.shift).sum > 0 => k }
        case l: LevelDef[?] => levelSeries(series, l, b.filter, at - b.shift, Group.All).iterator.map(_._1)
      keysWithData.map(k => Group.of(keys, k.labels))
    }.toSet

  /** Groups (values of `keys`) where every leaf of `s` has base data in its window. */
  def groupsWithData(s: Signal, keys: List[String], series: Series, window: FiniteDuration, at: FiniteDuration): Set[Map[String, String]] =
    observedGroups(s, keys, series, window, at).filter(g => s.bases.forall(b => baseData(series, b, window, at, Group(keys, g)) > 0))

  /** Whether `group` has data: every leaf has at least `max(1, minEvents)` base events (or a level series with a
    * value) in its window.
    */
  def hasData(alert: Alert, series: Series, at: FiniteDuration, group: Group): Boolean =
    alert.signal.bases.forall(b => baseData(series, b, alert.window, at, group) >= alert.minEvents.getOrElse(1L).max(1L))

  /** Value steps of a level series, oldest first: each gauge sample, or the running sum of up-down counter deltas. */
  private def steps(metric: LevelDef[?], samples: Vector[Sample]): Vector[Sample] = metric match
    case _: GaugeDef[?] => samples
    case _: UpDownCounterDef[?] =>
      samples.scanLeft(Sample(Duration.Zero, 0.0))((acc, s) => Sample(s.at, acc.delta + s.delta)).tail

  /** Steps of the series of `metric` matching `filter` and `group` that have a value at `at`. Level series never go
    * stale: the SDK keeps exporting the last value.
    */
  private def levelSeries(series: Series, metric: LevelDef[?], filter: Filter[?], at: FiniteDuration, group: Group) =
    selected(series, metric.name, filter, group, Map.empty)
      .map((k, samples) => k -> steps(metric, samples).filter(_.at <= at))
      .filter(_._2.nonEmpty)
      .toVector

  private def valueAt(steps: Vector[Sample], t: FiniteDuration): Option[Double] =
    steps.findLast(_.at <= t).map(_.delta)

  /** Time-weighted mean of a step function over `[max(from, first step), to]`; the value itself over an instant. */
  private def timeAverage(steps: Vector[Sample], from: FiniteDuration, to: FiniteDuration): Double =
    val start  = if steps.head.at > from then steps.head.at else from
    val points = (start +: steps.map(_.at).filter(t => t > start && t <= to)) :+ to
    val spans  = points.zip(points.tail).map((a, b) => (b - a).toNanos.toDouble * valueAt(steps, a).get)
    val length = (to - start).toNanos.toDouble
    if length == 0 then valueAt(steps, to).get else spans.sum / length

  /** Value of a level leaf over `(at - window, at]`: no value without a series. */
  private def level(s: Signal.Level[?], series: Series, window: FiniteDuration, at: FiniteDuration, group: Group): Option[Double] =
    val matching = levelSeries(series, s.metric, s.filter, at, group).map(_._2)
    def inWindow(steps: Vector[Sample]) =
      valueAt(steps, at - window).toVector ++ steps.collect { case Sample(t, v) if t > at - window => v }
    Option.when(matching.nonEmpty) {
      s match
        case _: Signal.Last[?, ?]        => matching.map(valueAt(_, at).get).sum
        case _: Signal.AvgOverTime[?, ?] => matching.map(timeAverage(_, at - window, at)).sum
        case _: Signal.MaxOverTime[?, ?] => matching.flatMap(inWindow).max
        case _: Signal.MinOverTime[?, ?] => matching.flatMap(inWindow).min
    }

  /** Whether the alert's condition holds for `group` at `threshold`. */
  def condition(alert: Alert, threshold: Double, series: Series, at: FiniteDuration, group: Group = Group.All): Boolean =
    val crossed = alert.signal match
      case Signal.Max(h, f) => exceeding(series, h, f, threshold, alert.window, at, group) > 0
      case s =>
        signal(s, series, alert.window, at, group).exists { v =>
          alert.comparator match
            case Comparator.Above => v > threshold
            case Comparator.Below => v < threshold
        }
    val enoughEvents = alert.minEvents.forall(n => alert.signal.bases.forall(b => baseData(series, b, alert.window, at, group) >= n))
    crossed && enoughEvents
