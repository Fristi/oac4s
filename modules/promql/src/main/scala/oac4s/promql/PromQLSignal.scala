package oac4s.promql

import oac4s.signal.Signal
import scala.concurrent.duration.FiniteDuration

/** PromQL for a [[Signal]]: the value of the signal over a range, optionally kept apart by labels. Shared by alert
  * rules (fixed window, one series) and dashboards (`$__rate_interval`, grouped, scoped by variables).
  */
object PromQLSignal:
  /** The signal over a fixed window, summed into one series. Ungrouped counts default to zero. */
  def signal(s: Signal, window: FiniteDuration): String = signal(s, Shape(Range.Fixed(window)))

  def signal(s: Signal, shape: Shape): String =
    val grouped = shape.by.nonEmpty
    s match
      case Signal.Count(m, f) =>
        val v = PromQL.aggregate(PrometheusNaming.eventsName(m), f, shape)
        // `or vector(0)` would add a label-less series next to the groups.
        if grouped then v else s"($v or vector(0))"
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

  /** Number of events of the signal's metric matching `f`, aggregated like the signal. */
  def events(metric: oac4s.MetricDef[?], f: oac4s.filter.Filter[?], shape: Shape): String =
    PromQL.aggregate(PrometheusNaming.eventsName(metric), f, shape)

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
      s"label_replace($acc, ${PromQL.quote(k)}, ${PromQL.quote(v.replace("$", "$$"))}, \"\", \"\")"
    }
    groups match
      case Nil      => "vector(1)"
      case g :: Nil => one(g)
      case gs       => gs.map(one).mkString("(", " or ", ")")
