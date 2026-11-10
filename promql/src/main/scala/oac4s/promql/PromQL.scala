package oac4s.promql

import oac4s.CounterDef
import oac4s.filter.Filter
import scala.concurrent.duration.FiniteDuration

/** Maps OpenTelemetry metric names to the names Prometheus stores them under. Mirrors Prometheus' default OTLP
  * translation strategy (`UnderscoreEscapingWithSuffixes`) for monotonic sums (counters).
  */
object PrometheusNaming:
  private val unitSuffixes: Map[String, String] = Map(
    "ms" -> "milliseconds", "s" -> "seconds", "us" -> "microseconds", "ns" -> "nanoseconds",
    "min" -> "minutes", "h" -> "hours", "d" -> "days",
    "By" -> "bytes", "KiBy" -> "kibibytes", "MiBy" -> "mebibytes", "GiBy" -> "gibibytes",
    "KBy" -> "kilobytes", "MBy" -> "megabytes", "GBy" -> "gigabytes",
    "%" -> "percent", "Hz" -> "hertz", "V" -> "volts", "A" -> "amperes", "J" -> "joules", "W" -> "watts"
  )

  private def sanitize(s: String): String =
    s.replaceAll("[^a-zA-Z0-9_:]", "_").replaceAll("_+", "_")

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

  def counterName(d: CounterDef[?]): String =
    val base     = sanitize(d.name)
    val withUnit = unitSuffix(d.effectiveUnit).fold(base)(s => if base.endsWith(s"_$s") then base else s"${base}_$s")
    if withUnit.endsWith("_total") then withUnit else s"${withUnit}_total"

/** Translates the backend-neutral [[Filter]] AST (and counter selections over it) to PromQL. */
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
      case Filter.Eq(lv)    => s"${lv.key}=${quote(lv.value)}"
      case Filter.NotEq(lv) => s"${lv.key}!=${quote(lv.value)}"
      case Filter.In(k, vs) => s"$k=~${quote(vs.map(v => escapeRegex(v.value)).mkString("|"))}"
      case other            => sys.error(s"unexpected filter atom: $other")
    }.mkString(",")

  def selector(metric: CounterDef[?], f: Filter[?]): String =
    val m = matchers(f)
    if m.isEmpty then PrometheusNaming.counterName(metric) else s"${PrometheusNaming.counterName(metric)}{$m}"

  /** Total increase of the matching series over the window. */
  def increase(metric: CounterDef[?], f: Filter[?], window: FiniteDuration): String =
    s"sum(increase(${selector(metric, f)}[${duration(window)}]))"

  /** Number literal without a trailing `.0` for whole values. */
  def num(d: Double): String =
    if d.isWhole && math.abs(d) < 1e15 then d.toLong.toString else d.toString
