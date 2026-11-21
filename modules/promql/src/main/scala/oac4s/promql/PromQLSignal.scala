package oac4s.promql

import oac4s.signal.Signal
import scala.concurrent.duration.FiniteDuration

/** PromQL for a [[Signal]]: the value of the signal over a range, optionally kept apart by labels. Shared by alert
  * rules (fixed window, one series) and dashboards (`$__rate_interval`, grouped, scoped by variables).
  */
object PromQLSignal:
  /** The signal over a fixed window, summed into one series. Ungrouped counts default to zero. */
  def signal(s: Signal, window: FiniteDuration): String = unsafeSignal(s, Shape(Range.Fixed(window))) // ungrouped: can't fail

  /** The signal per group of `shape.by`. A standalone ungrouped count defaults to zero; inside composites leaves
    * don't (see [[Signal]]), and grouped `orZero` fills `shape.expected`, so it fails when that is empty.
    */
  def signal(s: Signal, shape: Shape): Either[String, String] = s match
    case Signal.Count(m, f) =>
      val v = PromQL.aggregate(PrometheusNaming.eventsName(m), f, shape)
      // `or vector(0)` would add a label-less series next to the groups.
      Right(if shape.by.nonEmpty then v else s"($v or vector(0))")
    case l: Signal.Leaf => Right(leaf(l, shape))
    case _              => expr(s, shape)

  /** Like [[signal]], but throws `IllegalArgumentException` on invalid input. */
  def unsafeSignal(s: Signal, shape: Shape): String =
    signal(s, shape).fold(e => throw IllegalArgumentException(e), identity)

  private def expr(s: Signal, shape: Shape): Either[String, String] = s match
    case Signal.Count(m, f) => Right(PromQL.aggregate(PrometheusNaming.eventsName(m), f, shape))
    case l: Signal.Leaf     => Right(leaf(l, shape))
    case Signal.Const(k)    => Right(PromQL.num(k))
    case Signal.Binary(op, a, b) =>
      // Constants are scalars, which match every series; vectors are matched on the groups.
      val on = if a.leaves.isEmpty || b.leaves.isEmpty then "" else s" on(${shape.by.mkString(", ")})"
      for
        x <- expr(a, shape)
        y <- expr(b, shape)
      yield s"($x ${op.symbol}$on $y)"
    case Signal.Apply(fn, a) =>
      expr(a, shape).flatMap { x =>
        fn match
          case Signal.Fn.Abs         => Right(s"abs($x)")
          case Signal.Fn.Log2        => Right(s"log2($x)")
          case Signal.Fn.Log10       => Right(s"log10($x)")
          case Signal.Fn.ClampMin(k) => Right(s"clamp_min($x, ${PromQL.num(k)})")
          case Signal.Fn.ClampMax(k) => Right(s"clamp_max($x, ${PromQL.num(k)})")
          case Signal.Fn.OrZero if shape.by.isEmpty => Right(s"($x or vector(0))")
          case Signal.Fn.OrZero =>
            shape.expected.filter(_.nonEmpty) match
              case Some(gs) => Right(s"($x or (${expectedGroups(gs)} * 0))")
              case None     => Left(s"orZero grouped by ${shape.by.mkString(", ")} needs the expected groups (closed labels)")
      }
    case Signal.Per(c, unit) =>
      val rate = PromQL.aggregate(PrometheusNaming.eventsName(c.metric), c.filter, shape.copy(perSecond = true))
      Right(if unit.toSeconds == 1 then rate else s"($rate * ${unit.toSeconds})")
    case Signal.Shift(a, by) => expr(a, shape.copy(offset = shape.offset + by))

  private def leaf(s: Signal.Leaf, shape: Shape): String =
    val grouped = shape.by.nonEmpty
    s match
      case Signal.Count(m, f) => PromQL.aggregate(PrometheusNaming.eventsName(m), f, shape)
      case Signal.Sum(h, f)   => PromQL.aggregate(s"${PrometheusNaming.histogramName(h)}_sum", f, shape)
      case Signal.Ratio(m, base, subset) =>
        val num = PromQL.aggregate(PrometheusNaming.eventsName(m), base && subset, shape)
        val den = PromQL.aggregate(PrometheusNaming.eventsName(m), base, shape)
        // Groups without matching subset events are 0, not missing.
        if grouped then s"(($num or $den * 0) / $den)" else s"(($num or vector(0)) / $den)"
      case Signal.FractionAbove(h, f, bound) =>
        s"(1 - (${PromQL.bucket(h, f, bound, shape)} / ${events(h, f, shape)}))"
      case Signal.Quantile(h, f, q) =>
        s"histogram_quantile(${PromQL.num(q)}, ${PromQL.buckets(h, f, shape)})"
      case Signal.Max(h, f) =>
        // Upper bound of the highest bucket with observations: classic histograms keep no exact max.
        s"histogram_quantile(1, ${PromQL.buckets(h, f, shape)})"
      case Signal.Mean(h, f) =>
        s"(${PromQL.aggregate(s"${PrometheusNaming.histogramName(h)}_sum", f, shape)} / ${events(h, f, shape)})"
      case Signal.Last(m, f)        => PromQL.overTime(PrometheusNaming.levelName(m), f, shape, "last_over_time", "sum")
      case Signal.AvgOverTime(m, f) => PromQL.overTime(PrometheusNaming.levelName(m), f, shape, "avg_over_time", "sum")
      case Signal.MaxOverTime(m, f) => PromQL.overTime(PrometheusNaming.levelName(m), f, shape, "max_over_time", "max")
      case Signal.MinOverTime(m, f) => PromQL.overTime(PrometheusNaming.levelName(m), f, shape, "min_over_time", "min")

  /** Number of events of the signal's metric matching `f`, aggregated like the signal. */
  def events(metric: oac4s.EventDef[?], f: oac4s.filter.Filter[?], shape: Shape): String =
    PromQL.aggregate(PrometheusNaming.eventsName(metric), f, shape)

  /** Groups where every leaf of `s` has base data in its own (shifted) window: events passing `cutoff` (e.g. `> 0`)
    * for counters and histograms, any value for gauges and up-down counters. Valued with the first leaf's base data.
    */
  def present(s: Signal, shape: Shape, cutoff: String): String =
    val bases = s.bases.foldLeft(List.empty[Signal.Base]) { (acc, b) =>
      if acc.exists(a => (a.metric eq b.metric) && a.filter == b.filter && a.shift == b.shift) then acc else acc :+ b
    }
    def one(b: Signal.Base) = baseData(b, shape, cutoff)
    bases match
      // Every leaf defaults to zero: every group has data. Needs closed labels, as `orZero` does.
      case Nil      => expectedGroups(shape.expected.getOrElse(Nil))
      case b :: Nil => one(b)
      case bs       => bs.map(b => s"(${one(b)})").mkString(s" and on(${shape.by.mkString(", ")}) ")

  /** Groups where `b` has base data: its events passing `cutoff`, or for a level metric the number of series with a
    * value in the window, above zero. `cutoff` (e.g. `minEvents`) only applies to events.
    */
  def baseData(b: Signal.Base, shape: Shape, cutoff: String): String =
    val shifted = shape.copy(offset = shape.offset + b.shift)
    b.metric match
      case e: oac4s.EventDef[?] => s"${events(e, b.filter, shifted)} $cutoff"
      case l: oac4s.LevelDef[?] =>
        s"${PromQL.overTime(PrometheusNaming.levelName(l), b.filter, shifted, "last_over_time", "count")} > 0"

  /** Number of observations of `h` matching `f` above the bucket bound `bound`: all of them minus the `le` bucket.
    * Above zero exactly when the max is above `bound`.
    */
  def exceeding(h: oac4s.HistogramDef[?], f: oac4s.filter.Filter[?], bound: Double, shape: Shape): String =
    s"(${events(h, f, shape)} - ${PromQL.bucket(h, f, bound, shape)})"

  /** One series per group, valued 1, carrying the group's labels: the cross product of the labels' value sets
    * spelled out with `label_replace`. `vector(1)` for no groups.
    */
  def expectedGroups(groups: List[Map[String, String]]): String =
    def one(g: Map[String, String]) = g.toList.sortBy(_._1).foldLeft("vector(1)") { case (acc, (k, v)) =>
      s"label_replace($acc, ${PromQL.quote(PrometheusNaming.labelName(k))}, ${PromQL.quote(v.replace("$", "$$"))}, \"\", \"\")"
    }
    groups match
      case Nil      => "vector(1)"
      case g :: Nil => one(g)
      case gs       => gs.map(one).mkString("(", " or ", ")")
