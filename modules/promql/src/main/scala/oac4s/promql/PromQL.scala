package oac4s.promql

import oac4s.{CounterDef, EventDef, GaugeDef, HistogramDef, LevelDef, MetricDef, UpDownCounterDef}
import oac4s.filter.Filter
import scala.concurrent.duration.FiniteDuration

/** Maps OpenTelemetry metric names to the names Prometheus stores them under. Mirrors Prometheus' default OTLP
  * translation strategy (`UnderscoreEscapingWithSuffixes`) for monotonic sums (counters), explicit-bucket
  * histograms (classic `_bucket` / `_sum` / `_count` series), gauges and non-monotonic sums (up-down counters).
  */
object PrometheusNaming:
  private val unitSuffixes: Map[String, String] = Map(
    "ms" -> "milliseconds", "s" -> "seconds", "us" -> "microseconds", "ns" -> "nanoseconds",
    "min" -> "minutes", "h" -> "hours", "d" -> "days",
    "By" -> "bytes", "KiBy" -> "kibibytes", "MiBy" -> "mebibytes", "GiBy" -> "gibibytes",
    "TiBy" -> "tebibytes", "KBy" -> "kilobytes", "MBy" -> "megabytes", "GBy" -> "gigabytes", "TBy" -> "terabytes",
    "m" -> "meters", "g" -> "grams", "Cel" -> "celsius",
    "%" -> "percent", "Hz" -> "hertz", "V" -> "volts", "A" -> "amperes", "J" -> "joules", "W" -> "watts"
  )

  private def sanitize(s: String): String =
    s.replaceAll("[^a-zA-Z0-9_:]", "_").replaceAll("_+", "_")

  /** The Prometheus label name of an OpenTelemetry attribute key: characters other than `[a-zA-Z0-9_]` become `_`
    * (`jvm.memory.type` -> `jvm_memory_type`), and a leading digit gets a `key_` prefix.
    */
  def labelName(key: String): String =
    val n = key.replaceAll("[^a-zA-Z0-9_]", "_")
    if n.headOption.exists(_.isDigit) then s"key_$n" else n

  private def unitSuffix(unit: Option[String]): Option[String] =
    unit.map(_.trim).filter(u => u.nonEmpty && u != "1" && !u.startsWith("{")).map { u =>
      u.split('/') match
        case Array(num, per) =>
          s"${unitSuffixes.getOrElse(num, sanitize(num))}_per_${perUnit(per)}"
        case _ => unitSuffixes.getOrElse(u, sanitize(u))
    }

  private def perUnit(u: String): String = u match
    case "s"   => "second"
    case "m"   => "minute"
    case "h"   => "hour"
    case "d"   => "day"
    case other => unitSuffixes.getOrElse(other, sanitize(other))

  private def withUnit(d: MetricDef[?]): String =
    val base = sanitize(d.name)
    unitSuffix(d.effectiveUnit).fold(base)(s => if base.endsWith(s"_$s") then base else s"${base}_$s")

  def counterName(d: CounterDef[?]): String =
    val n = withUnit(d)
    if n.endsWith("_total") then n else s"${n}_total"

  /** Gauges get no `_total`; a dimensionless (`"1"`) gauge gets `_ratio`, as Prometheus does for gauges only. */
  def gaugeName(d: GaugeDef[?]): String =
    val n = withUnit(d)
    if d.effectiveUnit.map(_.trim).contains("1") && !n.endsWith("_ratio") then s"${n}_ratio" else n

  /** Non-monotonic sums get no `_total`. */
  def upDownCounterName(d: UpDownCounterDef[?]): String = withUnit(d)

  /** The series holding the values of `d`. */
  def levelName(d: LevelDef[?]): String = d match
    case g: GaugeDef[?]         => gaugeName(g)
    case u: UpDownCounterDef[?] => upDownCounterName(u)

  /** Base name of a histogram; its series are `<base>_bucket`, `<base>_sum` and `<base>_count`. */
  def histogramName(d: HistogramDef[?]): String = withUnit(d)

  /** The series counting events of `d`: a counter's `_total`, a histogram's `_count`. */
  def eventsName(d: EventDef[?]): String = d match
    case c: CounterDef[?]   => counterName(c)
    case h: HistogramDef[?] => s"${histogramName(h)}_count"

  /** Value of the `le` label of the bucket with upper bound `bound`, formatted like Prometheus' OTLP translation
    * (Go's `FormatFloat(bound, 'f', -1, 64)`): `0.3`, `1`, `250`.
    */
  def leValue(bound: Double): String =
    BigDecimal(bound).bigDecimal.stripTrailingZeros.toPlainString

/** Translates the backend-neutral [[Filter]] AST (and metric selections over it) to PromQL. */
object PromQL:
  def duration(d: FiniteDuration): String =
    val ms    = d.toMillis
    val units = List(86400000L -> "d", 3600000L -> "h", 60000L -> "m", 1000L -> "s", 1L -> "ms")
    units.collectFirst { case (size, u) if ms % size == 0 => s"${ms / size}$u" }.get

  def quote(v: String): String =
    "\"" + v.flatMap {
      case '\\' => "\\\\"
      case '"'  => "\\\""
      case '\n' => "\\n"
      case c    => c.toString
    } + "\""

  def escapeRegex(v: String): String =
    v.flatMap(c => if "\\.^$|?*+()[]{}".contains(c) then s"\\$c" else c.toString)

  /** Comma-separated label matchers; empty for [[Filter.All]]. */
  def matchers(f: Filter[?]): String =
    f.atoms.map {
      case Filter.Eq(lv)    => s"${PrometheusNaming.labelName(lv.key)}=${quote(lv.value)}"
      case Filter.NotEq(lv) => s"${PrometheusNaming.labelName(lv.key)}!=${quote(lv.value)}"
      case Filter.In(k, vs) => s"${PrometheusNaming.labelName(k)}=~${quote(vs.map(v => escapeRegex(v.value)).mkString("|"))}"
      case other            => sys.error(s"unexpected filter atom: $other")
    }.mkString(",")

  /** Label matchers of `f` followed by the raw matchers in `extra` (e.g. `env=~"$env"`). */
  def matchers(f: Filter[?], extra: List[String]): String =
    (matchers(f) :: extra).filter(_.nonEmpty).mkString(",")

  def selector(series: String, f: Filter[?], extra: List[String] = Nil): String =
    val m = matchers(f, extra)
    if m.isEmpty then series else s"$series{$m}"

  /** Selects the events of `metric` (see [[PrometheusNaming.eventsName]]). */
  def selector(metric: EventDef[?], f: Filter[?]): String = selector(PrometheusNaming.eventsName(metric), f)

  /** Sum of the per-series increase (or rate) of the matching series, aggregated as `shape` says. */
  def aggregate(series: String, f: Filter[?], shape: Shape, extraBy: List[String] = Nil): String =
    s"${shape.sum(extraBy)}(${shape.fn}(${selector(series, f, shape.scope)}[${shape.range.render}]${shape.offsetClause}))"

  /** `op` across the matching series of `fn` (e.g. `last_over_time`) of each series over the range. */
  def overTime(series: String, f: Filter[?], shape: Shape, fn: String, op: String): String =
    s"${shape.agg(op)}($fn(${selector(series, f, shape.scope)}[${shape.range.render}]${shape.offsetClause}))"

  /** Total increase of the matching series over the window. */
  def increase(series: String, f: Filter[?], window: FiniteDuration): String =
    aggregate(series, f, Shape(Range.Fixed(window)))

  /** Number of events of `metric` matching `f` within the window. */
  def increase(metric: EventDef[?], f: Filter[?], window: FiniteDuration): String =
    increase(PrometheusNaming.eventsName(metric), f, window)

  /** Increase of `h`'s buckets, kept apart by `le` (plus `shape.by`): the input of `histogram_quantile`. */
  def buckets(h: HistogramDef[?], f: Filter[?], shape: Shape): String =
    aggregate(s"${PrometheusNaming.histogramName(h)}_bucket", f, shape, extraBy = List("le"))

  /** Increase of the single bucket of `h` with upper bound `bound`. */
  def bucket(h: HistogramDef[?], f: Filter[?], bound: Double, shape: Shape): String =
    val le = s"le=${quote(PrometheusNaming.leValue(bound))}"
    aggregate(s"${PrometheusNaming.histogramName(h)}_bucket", f, shape.copy(scope = shape.scope :+ le))

  /** Increase of `h`'s buckets, kept apart by `le`: the input of `histogram_quantile`. */
  def bucketIncrease(h: HistogramDef[?], f: Filter[?], window: FiniteDuration): String =
    buckets(h, f, Shape(Range.Fixed(window)))

  /** Increase of the single bucket of `h` with upper bound `bound`. */
  def bucketIncrease(h: HistogramDef[?], f: Filter[?], bound: Double, window: FiniteDuration): String =
    bucket(h, f, bound, Shape(Range.Fixed(window)))

  /** Increase of `h`'s observation sum. */
  def sumIncrease(h: HistogramDef[?], f: Filter[?], window: FiniteDuration): String =
    increase(s"${PrometheusNaming.histogramName(h)}_sum", f, window)

  /** Number literal without a trailing `.0` for whole values. */
  def num(d: Double): String =
    if d.isWhole && math.abs(d) < 1e15 then d.toLong.toString else d.toString

/** Range of a range-vector selector: a fixed duration, or an expression such as Grafana's `$__rate_interval`. */
enum Range:
  case Fixed(window: FiniteDuration)
  case Raw(expr: String)

  def render: String = this match
    case Fixed(w) => PromQL.duration(w)
    case Raw(e)   => e

/** How a query selects and aggregates series.
  *
  * @param range     range of every range-vector selector
  * @param by        Prometheus label names (see [[PrometheusNaming.labelName]]) to keep apart (`sum by (...)`); empty sums everything into one series
  * @param scope     raw matchers added to every selector, e.g. dashboard variables (`env=~"$env"`)
  * @param perSecond `rate` (per second) instead of `increase` (per range)
  * @param offset    how far in the past every selector looks (`offset`); zero for now
  * @param expected  every group of `by`, for zero-filling grouped signals (`orZero`); `None` if a label is open
  */
final case class Shape(
    range: Range,
    by: List[String] = Nil,
    scope: List[String] = Nil,
    perSecond: Boolean = false,
    offset: FiniteDuration = FiniteDuration(0, "s"),
    expected: Option[List[Map[String, String]]] = Some(Nil)
):
  def fn: String = if perSecond then "rate" else "increase"

  /** ` offset 7d`, or empty. */
  def offsetClause: String = if offset.toMillis > 0 then s" offset ${PromQL.duration(offset)}" else ""

  /** `sum` or `sum by (k1, k2) `, ready to be followed by the parenthesised argument. */
  def sum(extraBy: List[String] = Nil): String = agg("sum", extraBy)

  /** `op` or `op by (k1, k2) `, ready to be followed by the parenthesised argument. */
  def agg(op: String, extraBy: List[String] = Nil): String = extraBy ++ by match
    case Nil => op
    case ks  => s"$op by (${ks.mkString(", ")}) "
