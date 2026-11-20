package oac4s.dashboards.grafana

import _root_.squants.time.{Milliseconds, Seconds}
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import io.circe.Json
import io.circe.parser.parse
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.metrics.`export`.PeriodicMetricReader
import munit.CatsEffectSuite
import oac4s.dashboards.*
import oac4s.grafana.GrafanaDatasource
import oac4s.otel4s.{Otel4sCounterAlgebra, Otel4sHistogramAlgebra}
import org.testcontainers.DockerClientFactory
import org.testcontainers.grafana.LgtmStackContainer
import org.typelevel.otel4s.oteljava.OtelJava
import java.net.{URI, URLEncoder}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit
import scala.concurrent.duration.*

/** End-to-end against `grafana/otel-lgtm`: the SDK-rendered dashboard is provisioned into Grafana, metrics are
  * emitted through the core algebras (otel4s -> OTLP -> Prometheus), and every panel query, with its variables
  * substituted as Grafana would, must return data.
  *
  * Requires Docker; skipped otherwise.
  */
class GrafanaDashboardsE2ESuite extends CatsEffectSuite:
  override val munitIOTimeout: Duration = 5.minutes

  private val LgtmImage     = "grafana/otel-lgtm:0.40.0"
  private val Docker        = new munit.Tag("docker")
  private val DatasourceUid = "prometheus"
  private val renderer      = GrafanaDashboardRenderer(GrafanaDatasource.Prometheus(DatasourceUid))
  private val dashboard     = HttpDashboard.dashboard

  private def dockerAvailable: Boolean =
    try DockerClientFactory.instance().isDockerAvailable
    catch case _: Throwable => false

  private def lgtm: Resource[IO, LgtmStackContainer] =
    Resource.make(IO.blocking {
      val c = new LgtmStackContainer(LgtmImage)
      c.withStartupTimeout(java.time.Duration.ofMinutes(3))
      c.start()
      c
    })(c => IO.blocking(c.stop()))

  private def sdk(otlpHttpUrl: String): Resource[IO, OpenTelemetrySdk] =
    Resource.make(IO.delay {
      val exporter = OtlpHttpMetricExporter.builder().setEndpoint(s"$otlpHttpUrl/v1/metrics").build()
      val reader   = PeriodicMetricReader.builder(exporter).setInterval(java.time.Duration.ofHours(1)).build()
      OpenTelemetrySdk.builder().setMeterProvider(SdkMeterProvider.builder().registerMetricReader(reader).build()).build()
    })(s => IO.blocking(s.shutdown().join(10, TimeUnit.SECONDS)).void)

  private def flush(s: OpenTelemetrySdk): IO[Unit] =
    IO.blocking(assert(s.getSdkMeterProvider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess, "OTLP export failed"))

  private val http = HttpClient.newHttpClient()
  private val auth = "Basic " + Base64.getEncoder.encodeToString("admin:admin".getBytes(StandardCharsets.UTF_8))

  private def send(req: HttpRequest.Builder): IO[HttpResponse[String]] =
    IO.blocking(http.send(req.header("Authorization", auth).build(), HttpResponse.BodyHandlers.ofString()))

  private def getJson(url: String): IO[Json] =
    send(HttpRequest.newBuilder(URI.create(url))).flatMap { r =>
      IO.fromEither(parse(r.body).leftMap(e => new RuntimeException(s"GET $url: HTTP ${r.statusCode}: ${r.body}", e)))
    }

  /** Every query expression of the stored dashboard, including panels inside collapsed rows. */
  private def exprs(d: Json): List[(String, String)] =
    def go(ps: List[Json]): List[(String, String)] = ps.flatMap { p =>
      val c     = p.hcursor
      val title = c.get[String]("title").getOrElse("")
      c.downField("targets").values.toList.flatten.flatMap(_.hcursor.get[String]("expr").toOption).map(title -> _) ++
        go(c.downField("panels").values.toList.flatten)
    }
    go(d.hcursor.downField("panels").values.toList.flatten)

  /** The variable values Grafana would use: the defaults, `.*` for All; `$__rate_interval` as a fixed range. */
  private def substitute(expr: String): String =
    dashboard.variables.foldLeft(expr.replace("$__rate_interval", "5m")) { (e, v) =>
      val value = if v.defaultValues.isEmpty then ".*" else v.defaultValues.mkString("|")
      e.replace("$" + v.name, value)
    }

  private def resultSize(grafanaUrl: String, expr: String): IO[Int] =
    getJson(
      s"$grafanaUrl/api/datasources/proxy/uid/$DatasourceUid/api/v1/query?query=" + URLEncoder.encode(expr, StandardCharsets.UTF_8)
    ).map(_.hcursor.downField("data").downField("result").values.fold(0)(_.size))

  private def eventually[A](timeout: FiniteDuration)(check: IO[A])(ok: A => Boolean): IO[A] =
    IO.monotonic.map(_ + timeout).flatMap { end =>
      def loop: IO[A] = check.flatMap { a =>
        if ok(a) then IO.pure(a)
        else IO.monotonic.flatMap(now => if now > end then IO.pure(a) else IO.sleep(1.second) >> loop)
      }
      loop
    }

  test("SDK-rendered dashboard provisions into Grafana and every panel query returns data".tag(Docker)):
    assume(dockerAvailable, "Docker is not available")
    lgtm.use { c =>
      val grafanaUrl = c.getGrafanaHttpUrl
      val req = Requests.route := Route.Home
      val labels = List(Requests.env := Env.Prod, Requests.tenant := Tenant.Acme)
      val lat    = List(Latency.route := Route.Home, Latency.env := Env.Prod, Latency.tenant := Tenant.Acme)
      for
        posted <- send(
          HttpRequest.newBuilder(URI.create(s"$grafanaUrl/api/dashboards/db"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(renderer.provisioningJson(dashboard)))
        )
        _       = assert(posted.statusCode / 100 == 2, s"dashboard provisioning failed: HTTP ${posted.statusCode}: ${posted.body}")
        stored <- getJson(s"$grafanaUrl/api/dashboards/uid/${dashboard.uid}").map(_.hcursor.downField("dashboard").focus.get)
        queries = exprs(stored)
        _       = assertEquals(queries.size, 5, stored.noSpaces)
        _ <- sdk(c.getOtlpHttpUrl).use { jsdk =>
          for
            otel  <- OtelJava.fromJOpenTelemetry[IO](jsdk)
            meter <- otel.meterProvider.get("http")
            alg    = Otel4sCounterAlgebra[IO](meter)
            hal    = Otel4sHistogramAlgebra[IO](meter)
            ctr   <- alg.unsafeCounter(Requests)
            h     <- hal.unsafeHistogram(Latency)
            // Baseline so rate() has two samples per series.
            _ <- List(Outcome.Ok, Outcome.Failed).traverse_(o => alg.add(ctr, 0L, (req :: (Requests.outcome := o) :: labels)*))
            _ <- hal.record(h, Milliseconds(50), lat*)
            _ <- flush(jsdk)
            _ <- IO.sleep(2.seconds)
            _ <- alg.add(ctr, 30L, (req :: (Requests.outcome := Outcome.Ok) :: labels)*)
            _ <- alg.add(ctr, 3L, (req :: (Requests.outcome := Outcome.Failed) :: labels)*)
            _ <- List(Milliseconds(80), Milliseconds(250), Seconds(2)).traverse_(v => hal.record(h, v, lat*))
            _ <- flush(jsdk)
          yield ()
        }
        sizes <- queries.traverse { (title, e) =>
          eventually(60.seconds)(resultSize(grafanaUrl, substitute(e)))(_ > 0).map(n => (title, substitute(e), n))
        }
      yield sizes.foreach((title, e, n) => assert(n > 0, s"panel '$title' returned no data for: $e"))
    }
