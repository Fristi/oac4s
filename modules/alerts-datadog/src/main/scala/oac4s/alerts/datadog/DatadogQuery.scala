package oac4s.alerts.datadog

import com.datadog.api.client.v1.model.OnMissingDataOption
import oac4s.{CounterDef, EventDef, HistogramDef}
import oac4s.alerts.*
import oac4s.filter.Filter
import scala.concurrent.duration.FiniteDuration

/** Compiles alert signals to Datadog metric monitor queries.
  *
  * Assumes metrics reach Datadog through OTLP (Datadog Agent or exporter) with default settings: names are kept as
  * defined (`billing_service.webhook_handler_result`), attributes become tags, counters become `count` metrics and
  * histograms become distributions (`histograms.mode: distributions`), queried with `count:`, `sum:` and `pXX:`.
  * Gauges and up-down counters become `gauge` metrics; up-down counters only with cumulative temporality (the
  * default), since delta temporality would turn them into counts.
  */
object DatadogQuery:
  /** Percentiles Datadog computes for distributions. */
  val Percentiles: Map[Double, String] = Map(0.5 -> "p50", 0.75 -> "p75", 0.9 -> "p90", 0.95 -> "p95", 0.99 -> "p99")

  /** Datadog normalises tags to lower case, with characters outside `[a-z0-9_\-:./]` replaced by `_`. */
  def tag(s: String): String = s.toLowerCase.replaceAll("[^a-z0-9_\\-:./]", "_")

  /** Tag scope of a query: `{*}` for [[Filter.All]], otherwise the matchers joined with `AND`. */
  def scope(f: Filter[?]): String =
    val atoms = f.atoms.map {
      case Filter.Eq(lv)    => s"${tag(lv.key)}:${tag(lv.value)}"
      case Filter.NotEq(lv) => s"!${tag(lv.key)}:${tag(lv.value)}"
      case Filter.In(k, vs) => s"${tag(k)} IN (${vs.map(v => tag(v.value)).mkString(",")})"
      case other            => sys.error(s"unexpected filter atom: $other")
    }
    if atoms.isEmpty then "{*}" else atoms.mkString("{", " AND ", "}")

  /** Monitor evaluation window, e.g. `last_15m`. Datadog windows are whole minutes. */
  def window(d: FiniteDuration): Either[String, String] =
    val minutes = d.toMinutes
    if minutes < 1 || d.toMillis % 60000 != 0 then Left(s"window must be whole minutes for Datadog, got $d")
    else if minutes % 1440 == 0 then Right(s"last_${minutes / 1440}d")
    else if minutes % 60 == 0 then Right(s"last_${minutes / 60}h")
    else Right(s"last_${minutes}m")

  /** Number literal without a trailing `.0` for whole values. */
  def num(d: Double): String =
    if d.isWhole && math.abs(d) < 1e15 then d.toLong.toString else d.toString

  /** Grouping clause of a space aggregation, e.g. ` by {handler,outcome}`; empty when ungrouped. */
  def by(keys: List[String]): String = if keys.isEmpty then "" else keys.map(tag).mkString(" by {", ",", "}")

  /** Number of events of `metric` matching `f`: counter increments or histogram observations. */
  def events(metric: EventDef[?], f: Filter[?], keys: List[String] = Nil): String = metric match
    case c: CounterDef[?]   => s"sum:${c.name}${scope(f)}${by(keys)}.as_count()"
    case h: HistogramDef[?] => s"count:${h.name}${scope(f)}${by(keys)}.as_count()"

  /** The signal part of a monitor query, i.e. everything before the comparison. Counts default to zero unless
    * `zero` is off (then a window without events has no data).
    */
  def signal(s: Signal, window: FiniteDuration, keys: List[String] = Nil, zero: Boolean = true): Either[String, String] =
    for
      w   <- DatadogQuery.window(window)
      agg <- timeAggregation(s)
      q <- s match
        case Signal.Count(m, f) => Right(if zero then s"default_zero(${events(m, f, keys)})" else events(m, f, keys))
        case l: Signal.Leaf     => leaf(l, keys)
        case _                  => expr(s, window, keys)
    yield s"$agg($w):$q"

  /** The time aggregation of the monitor. A query has a single one, so every leaf must agree on it. */
  def timeAggregation(s: Signal): Either[String, String] =
    def of(l: Signal.Leaf) = l match
      case _: Signal.Quantile[?, ?] => "percentile"
      case _: Signal.Max[?, ?]      => "max"
      case _: Signal.Last[?, ?]        => "last"
      case _: Signal.AvgOverTime[?, ?] => "avg"
      case _: Signal.MaxOverTime[?, ?] => "max"
      case _: Signal.MinOverTime[?, ?] => "min"
      case _                        => "sum"
    s.leaves.map(of).distinct match
      case Nil      => Right("sum")
      case a :: Nil => Right(a)
      case as       => Left(s"Datadog monitors have one time aggregation, but the signal mixes ${as.mkString(", ")}")

  private def leaf(s: Signal.Leaf, keys: List[String]): Either[String, String] =
    val b = by(keys)
    s match
      case Signal.Count(m, f) => Right(events(m, f, keys))
      case Signal.Sum(h, f)   => Right(s"sum:${h.name}${scope(f)}$b.as_count()")
      case Signal.Ratio(m, base, subset) =>
        Right(s"${events(m, base && subset, keys)} / ${events(m, base, keys)}")
      case Signal.FractionAbove(h, f, bound) =>
        Right(s"count(v: v>${num(bound)}):${h.name}${scope(f)}$b.as_count() / ${events(h, f, keys)}")
      case Signal.Quantile(h, f, q) =>
        Percentiles.get(q).toRight(
          s"Datadog only computes ${Percentiles.keys.toList.sorted.mkString(", ")} quantiles, got $q"
        ).map(p => s"$p:${h.name}${scope(f)}$b")
      case Signal.Max(h, f) =>
        // Distributions keep the exact max.
        Right(s"max:${h.name}${scope(f)}$b")
      case Signal.Mean(h, f) =>
        Right(s"sum:${h.name}${scope(f)}$b.as_count() / ${events(h, f, keys)}")
      // Space aggregation first, then time: these pairs agree with the per-series PromQL, see `Signal.Level`.
      case Signal.Last(m, f)        => Right(s"sum:${m.name}${scope(f)}$b")
      case Signal.AvgOverTime(m, f) => Right(s"sum:${m.name}${scope(f)}$b")
      case Signal.MaxOverTime(m, f) => Right(s"max:${m.name}${scope(f)}$b")
      case Signal.MinOverTime(m, f) => Right(s"min:${m.name}${scope(f)}$b")

  /** A composite: the formula over the leaves' queries. Datadog matches the queries by their `by` tags. */
  private def expr(s: Signal, window: FiniteDuration, keys: List[String]): Either[String, String] = s match
    case l: Signal.Leaf =>
      // Leaves that are already formulas are parenthesised, so operators around them bind as written.
      leaf(l, keys).map(q => if q.contains(" / ") then s"($q)" else q)
    case Signal.Const(k) => Right(num(k))
    case Signal.Binary(op, a, b) =>
      for x <- expr(a, window, keys); y <- expr(b, window, keys) yield s"($x ${op.symbol} $y)"
    case Signal.Apply(fn, a) =>
      expr(a, window, keys).map { x =>
        fn match
          case Signal.Fn.Abs         => s"abs($x)"
          case Signal.Fn.Log2        => s"log2($x)"
          case Signal.Fn.Log10       => s"log10($x)"
          case Signal.Fn.ClampMin(k) => s"clamp_min($x, ${num(k)})"
          case Signal.Fn.ClampMax(k) => s"clamp_max($x, ${num(k)})"
          case Signal.Fn.OrZero      => s"default_zero($x)"
      }
    case Signal.Per(c, unit) =>
      // Summed over the window, then scaled: `as_rate()` would be summed per point instead.
      Right(s"(${events(c.metric, c.filter, keys)} / ${num(window.toMillis.toDouble / unit.toMillis)})")
    case Signal.Shift(a, d) => expr(a, window, keys).map(x => s"timeshift($x, -${d.toSeconds})")

  def comparator(c: Comparator): String = c match
    case Comparator.Above => ">"
    case Comparator.Below => "<"

  /** Full monitor query: the signal compared with the critical threshold. */
  def query(alert: Alert): Either[String, String] =
    val critical = alert.thresholds.collectFirst { case (Severity.Critical, t) => t }.get
    val zero     = alert.onMissingData == OnMissingData.Default
    signal(alert.signal, alert.window, alert.groupKeys, zero).map(s => s"$s ${comparator(alert.comparator)} ${num(critical)}")

  /** Query of the monitor gating an alert on `minEvents`, if it has one. */
  def gate(alert: Alert): Option[Either[String, String]] =
    val cutoff = alert match
      case r: Alert.Ratio   => r.minEvents.map(n => (r.signal.metric, r.signal.base, n))
      case m: Alert.Measure => m.minEvents.map(n => (m.signal.metric, m.signal.filter, n))
      case _: Alert.Count | _: Alert.Expr | _: Alert.Level => None
    cutoff.map((metric, filter, n) => window(alert.window).map(w => s"sum($w):${events(metric, filter, alert.groupKeys)} >= $n"))

  /** Datadog's `on_missing_data` for the alert. */
  def onMissingData(o: OnMissingData): OnMissingDataOption = o match
    case OnMissingData.Default      => OnMissingDataOption.DEFAULT
    case OnMissingData.ShowNoData   => OnMissingDataOption.SHOW_NO_DATA
    case OnMissingData.NotifyNoData => OnMissingDataOption.SHOW_AND_NOTIFY_NO_DATA
    case OnMissingData.Resolve      => OnMissingDataOption.RESOLVE
