package oac4s.alerts.grafana

import cats.effect.{IO, Resource}
import io.circe.Json
import oac4s.alerts.{Severity, Signal}
import oac4s.alerts.conformance.*
import oac4s.otel4s.{Otel4sCounterAlgebra, Otel4sGaugeAlgebra, Otel4sHistogramAlgebra, Otel4sUpDownCounterAlgebra}
import oac4s.promql.{PrometheusNaming, Range, Shape}
import oac4s.promql.PromQLSignal as Q
import org.typelevel.otel4s.oteljava.OtelJava
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import scala.concurrent.duration.*

/** Grafana-managed alerts on Prometheus, in one `grafana/otel-lgtm` container.
  *
  * Each scenario gets its own rule group (rendered with [[GrafanaAlertRenderer]], provisioned through the HTTP API
  * as-is) and its own OpenTelemetry SDK, exporting OTLP every few seconds like an application. Metrics go through
  * the otel4s algebras, so naming and label translation are part of what is tested.
  */
final class GrafanaBackend(grafana: GrafanaHttp, otlpUrl: String) extends AlertBackend:
  private val renderer =
    GrafanaAlertRenderer.unsafeFrom(GrafanaDatasource.Prometheus(LgtmStack.DatasourceUid), folderUid = GrafanaBackend.FolderUid, interval = Scenario.Interval)

  def session(scenario: Scenario): Resource[IO, Session] =
    for
      _     <- Resource.eval(provision(scenario))
      jsdk  <- LgtmStack.sdk(otlpUrl, serviceName = scenario.id, exportEvery = 5.seconds)
      otel  <- Resource.eval(OtelJava.fromJOpenTelemetry[IO](jsdk))
      meter <- Resource.eval(otel.meterProvider.get(scenario.id))
    yield new Session:
      val counters   = Otel4sCounterAlgebra[IO](meter)
      val histograms = Otel4sHistogramAlgebra[IO](meter)
      val gauges     = Otel4sGaugeAlgebra[IO](meter)
      val upDownCounters = Otel4sUpDownCounterAlgebra[IO](meter)
      def flush: IO[Unit]                      = LgtmStack.flush(jsdk)
      def advance(d: FiniteDuration): IO[Unit] = IO.sleep(d)
      def observe: IO[Set[Instance]]           = instances(scenario.alerts.map(a => a.id -> a).toMap)
      def value(signal: Signal, window: FiniteDuration): IO[Option[Double]] =
        query(oac4s.promql.PromQLSignal.signal(signal, window))
      def values(signal: Signal, window: FiniteDuration, by: List[Signal.GroupBy]): IO[Map[Map[String, String], Double]] =
        val keys   = by.map(Signal.key)
        val shape  = Shape(Range.Fixed(window), by = keys.map(PrometheusNaming.labelName), expected = Signal.expectedGroups(by))
        val expr   = s"${Q.unsafeSignal(signal, shape)} and on(${shape.by.mkString(", ")}) (${Q.present(signal, shape, "> 0")})"
        grouped(expr, keys)
      // OTLP export, ingestion and a 10s evaluation tick, plus Grafana updating the alert state.
      val settle: FiniteDuration    = 60.seconds
      val pollEvery: FiniteDuration = 2.seconds

  /** The scenario's rule group; Grafana must store every rule we rendered. */
  private def provision(s: Scenario): IO[Unit] =
    if s.alerts.isEmpty then IO.unit
    else
      val path = s"/api/v1/provisioning/folder/${GrafanaBackend.FolderUid}/rule-groups/${s.id}"
      for
        _      <- grafana.sendJson("PUT", path, renderer.renderJson(s.id, s.alerts), "X-Disable-Provenance" -> "true")
        stored <- grafana.getJson(path)
        n       = stored.hcursor.downField("rules").values.map(_.size)
        _      <- IO.raiseUnless(n.contains(s.alerts.map(a => renderer.rules(a).size).sum))(RuntimeException(s"rules not stored: ${stored.noSpaces}"))
      yield ()

  /** Firing and no-data instances of the given alerts. No-data companion rules fire as `oac4s_state=nodata`. */
  private def instances(alerts: Map[String, oac4s.alerts.Alert]): IO[Set[Instance]] =
    grafana.getJson("/api/prometheus/grafana/api/v1/alerts").map { j =>
      j.hcursor.downField("data").downField("alerts").values.toList.flatten.flatMap { a =>
        val c      = a.hcursor
        val labels = c.downField("labels").as[Map[String, String]].getOrElse(Map.empty)
        for
          state <- c.downField("state").as[String].toOption.flatMap(GrafanaBackend.state)
          alert <- labels.get("alert_id").flatMap(alerts.get)
          sev   <- labels.get("severity").flatMap(GrafanaBackend.severity)
        yield
          val noData = labels.get(GrafanaAlertRenderer.StateLabel).contains("nodata")
          Instance(alert.id, sev, GrafanaBackend.group(labels, alert.groupKeys), if noData then InstanceState.NoData else state)
      }.toSet
    }

  /** Instant query returning one series per group of `keys`; `NaN` values are left out. */
  private def grouped(expr: String, keys: List[String]): IO[Map[Map[String, String], Double]] =
    grafana
      .getJson(s"/api/datasources/proxy/uid/${LgtmStack.DatasourceUid}/api/v1/query?query=" + URLEncoder.encode(expr, StandardCharsets.UTF_8))
      .map { j =>
        j.hcursor.downField("data").downField("result").values.toList.flatten.flatMap { r =>
          val c      = r.hcursor
          val labels = c.downField("metric").as[Map[String, String]].getOrElse(Map.empty)
          c.downField("value").downN(1).as[String].toOption.flatMap(_.toDoubleOption).filterNot(_.isNaN)
            .map(GrafanaBackend.group(labels, keys) -> _)
        }.toMap
      }

  /** Instant query through Grafana's data source proxy. No result and `NaN` (e.g. `0/0`) both mean no value. */
  private def query(expr: String): IO[Option[Double]] =
    grafana
      .getJson(s"/api/datasources/proxy/uid/${LgtmStack.DatasourceUid}/api/v1/query?query=" + URLEncoder.encode(expr, StandardCharsets.UTF_8))
      .flatMap { j =>
        val results = j.hcursor.downField("data").downField("result").values.toList.flatten
        results match
          case Nil => IO.pure(None)
          case r :: Nil =>
            IO.pure(r.hcursor.downField("value").downN(1).as[String].toOption.flatMap(_.toDoubleOption).filterNot(_.isNaN))
          case many => IO.raiseError(RuntimeException(s"expected one series for $expr, got ${many.size}: ${Json.arr(many*).noSpaces}"))
      }

object GrafanaBackend:
  val FolderUid = "oac4s-conformance"

  /** The values of `keys` among Prometheus `labels`, which store each key under its sanitized name. */
  def group(labels: Map[String, String], keys: List[String]): Map[String, String] =
    keys.flatMap(k => labels.get(PrometheusNaming.labelName(k)).map(k -> _)).toMap

  /** Grafana reports `Alerting`, `Alerting (NoData)`, `NoData`, `Pending`, `Normal`, ... */
  def state(s: String): Option[InstanceState] =
    val l = s.toLowerCase
    if l.startsWith("alerting") || l == "firing" then Some(InstanceState.Firing)
    else if l.startsWith("nodata") then Some(InstanceState.NoData)
    else None

  def severity(s: String): Option[Severity] = Severity.values.find(_.toString.equalsIgnoreCase(s))

  def resource: Resource[IO, AlertBackend] =
    for
      c <- LgtmStack.container
      grafana = GrafanaHttp(c.getGrafanaHttpUrl)
      _ <- Resource.eval(grafana.sendJson("POST", "/api/folders", s"""{"uid":"$FolderUid","title":"oac4s conformance"}"""))
    yield GrafanaBackend(grafana, c.getOtlpHttpUrl)

/** The conformance catalog against Grafana + Prometheus. Requires Docker; skipped otherwise. */
class GrafanaConformanceSuite extends AlertConformanceSuite:
  def backend: Resource[IO, AlertBackend] = GrafanaBackend.resource
  override def unavailable: Option[String] = Option.unless(LgtmStack.dockerAvailable)("Docker is not available")
