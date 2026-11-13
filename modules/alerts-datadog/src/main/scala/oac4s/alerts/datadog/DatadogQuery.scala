package oac4s.alerts.datadog

import oac4s.{CounterDef, HistogramDef, MetricDef}
import oac4s.alerts.*
import oac4s.filter.Filter
import scala.concurrent.duration.FiniteDuration

/** Compiles alert signals to Datadog metric monitor queries.
  *
  * Assumes metrics reach Datadog through OTLP (Datadog Agent or exporter) with default settings: names are kept as
  * defined (`billing_service.webhook_handler_result`), attributes become tags, counters become `count` metrics and
  * histograms become distributions (`histograms.mode: distributions`), queried with `count:`, `sum:` and `pXX:`.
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

  /** Number of events of `metric` matching `f`: counter increments or histogram observations. */
  def events(metric: MetricDef[?], f: Filter[?]): String = metric match
    case c: CounterDef[?]   => s"sum:${c.name}${scope(f)}.as_count()"
    case h: HistogramDef[?] => s"count:${h.name}${scope(f)}.as_count()"

  /** The signal part of a monitor query, i.e. everything before the comparison. */
  def signal(s: Signal, window: FiniteDuration): Either[String, String] =
    DatadogQuery.window(window).flatMap { w =>
      s match
        case Signal.Count(m, f) =>
          Right(s"sum($w):default_zero(${events(m, f)})")
        case Signal.Ratio(m, base, subset) =>
          Right(s"sum($w):${events(m, base && subset)} / ${events(m, base)}")
        case Signal.FractionAbove(h, f, bound) =>
          Right(s"sum($w):count(v: v>${num(bound)}):${h.name}${scope(f)}.as_count() / ${events(h, f)}")
        case Signal.Quantile(h, f, q) =>
          Percentiles.get(q).toRight(
            s"Datadog only computes ${Percentiles.keys.toList.sorted.mkString(", ")} quantiles, got $q"
          ).map(p => s"percentile($w):$p:${h.name}${scope(f)}")
        case Signal.Mean(h, f) =>
          Right(s"sum($w):sum:${h.name}${scope(f)}.as_count() / ${events(h, f)}")
    }

  def comparator(c: Comparator): String = c match
    case Comparator.Above => ">"
    case Comparator.Below => "<"

  /** Full monitor query: the signal compared with the critical threshold. */
  def query(alert: Alert): Either[String, String] =
    val critical = alert.thresholds.collectFirst { case (Severity.Critical, t) => t }.get
    signal(alert.signal, alert.window).map(s => s"$s ${comparator(alert.comparator)} ${num(critical)}")

  /** Query of the monitor gating an alert on `minEvents`, if it has one. */
  def gate(alert: Alert): Option[Either[String, String]] =
    val cutoff = alert match
      case r: Alert.Ratio   => r.minEvents.map(n => (r.signal.metric, r.signal.base, n))
      case m: Alert.Measure => m.minEvents.map(n => (m.signal.metric, m.signal.filter, n))
      case _: Alert.Count   => None
    cutoff.map((metric, filter, n) => window(alert.window).map(w => s"sum($w):${events(metric, filter)} >= $n"))
