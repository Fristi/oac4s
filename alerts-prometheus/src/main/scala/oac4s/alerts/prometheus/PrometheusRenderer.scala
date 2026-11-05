package oac4s.alerts.prometheus

import io.circe.Json
import io.circe.yaml.Printer
import oac4s.CounterDef
import oac4s.alerts.*
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.concurrent.duration.*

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
    val base       = sanitize(d.name)
    val withUnit   = unitSuffix(d.effectiveUnit).fold(base)(s => if base.endsWith(s"_$s") then base else s"${base}_$s")
    if withUnit.endsWith("_total") then withUnit else s"${withUnit}_total"

  /** Prometheus (v2-compatible) alert/label name: `[a-zA-Z_][a-zA-Z0-9_]*`. */
  def alertName(id: String): String =
    val s = id.replaceAll("[^a-zA-Z0-9_]", "_")
    if s.headOption.exists(_.isDigit) then s"_$s" else s

/** Renders the neutral alert model to PromQL. */
object PromQL:
  def duration(d: FiniteDuration): String =
    val ms = d.toMillis
    val units = List(86400000L -> "d", 3600000L -> "h", 60000L -> "m", 1000L -> "s", 1L -> "ms")
    units.collectFirst { case (size, u) if ms % size == 0 => s"${ms / size}$u" }.get

  private def quote(v: String): String =
    "\"" + v.flatMap {
      case '\\' => "\\\\"
      case '"'  => "\\\""
      case '\n' => "\\n"
      case c    => c.toString
    } + "\""

  private def escapeRegex(v: String): String =
    v.flatMap(c => if "\\.^$|?*+()[]{}".contains(c) then s"\\$c" else c.toString)

  def matchers(f: Filter[?]): String =
    f.atoms.map {
      case Filter.Eq(lv)       => s"${lv.key}=${quote(lv.value)}"
      case Filter.NotEq(lv)    => s"${lv.key}!=${quote(lv.value)}"
      case Filter.In(k, vs)    => s"$k=~${quote(vs.map(v => escapeRegex(v.value)).mkString("|"))}"
      case other               => sys.error(s"unexpected filter atom: $other")
    }.mkString(",")

  def selector(metric: CounterDef[?], f: Filter[?]): String =
    val m = matchers(f)
    if m.isEmpty then PrometheusNaming.counterName(metric) else s"${PrometheusNaming.counterName(metric)}{$m}"

  /** Total increase of the matching series over the window. */
  def increase(metric: CounterDef[?], f: Filter[?], window: FiniteDuration): String =
    s"sum(increase(${selector(metric, f)}[${duration(window)}]))"

  def signal(s: Signal, window: FiniteDuration): String = s match
    case Signal.Count(m, f) =>
      s"(${increase(m, f, window)} or vector(0))"
    case Signal.Ratio(m, base, subset) =>
      s"((${increase(m, base && subset, window)} or vector(0)) / ${increase(m, base, window)})"

  private def num(d: Double): String =
    if d.isWhole && math.abs(d) < 1e15 then d.toLong.toString else d.toString

  def condition(alert: Alert, threshold: Double): String =
    val op = alert.comparator match
      case Comparator.Above => ">"
      case Comparator.Below => "<"
    val cond = s"${signal(alert.signal, alert.window)} $op ${num(threshold)}"
    alert match
      case r: Alert.Ratio =>
        r.minEvents.fold(cond) { n =>
          s"($cond) and on() (${increase(r.signal.metric, r.signal.base, r.window)} >= $n)"
        }
      case _: Alert.Count => cond

/** Renders alerts as a Prometheus rule file (also loadable by Grafana Mimir / Grafana Cloud rulers). */
object PrometheusRenderer extends AlertRenderer[String]:
  def rules(alert: Alert): List[Json] =
    alert.thresholds.map { (severity, threshold) =>
      val sev = severity.toString.toLowerCase
      Json.obj(
        List(
          Some("alert" -> Json.fromString(PrometheusNaming.alertName(alert.id))),
          Some("expr" -> Json.fromString(PromQL.condition(alert, threshold))),
          alert.pendingFor.map(d => "for" -> Json.fromString(PromQL.duration(d))),
          Some(
            "labels" -> Json.obj(
              (alert.labels ++ Map("severity" -> sev, "alert_id" -> alert.id)).toList.sortBy(_._1)
                .map((k, v) => k -> Json.fromString(v))*
            )
          ),
          Some(
            "annotations" -> Json.obj(
              "summary"   -> Json.fromString(alert.description),
              "threshold" -> Json.fromString(threshold.toString)
            )
          )
        ).flatten*
      )
    }

  def toJson(group: String, alerts: List[Alert]): Json =
    Json.obj(
      "groups" -> Json.arr(
        Json.obj("name" -> Json.fromString(group), "rules" -> Json.fromValues(alerts.flatMap(rules)))
      )
    )

  private val printer = Printer(preserveOrder = true, dropNullKeys = true, maxScalarWidth = Int.MaxValue / 2)

  def render(group: String, alerts: List[Alert]): String = printer.pretty(toJson(group, alerts))

  def writeTo(path: Path, group: String, alerts: List[Alert]): Path =
    Files.writeString(path, render(group, alerts), StandardCharsets.UTF_8)
