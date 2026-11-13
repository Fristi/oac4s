package oac4s.alerts.grafana

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import io.circe.Json
import io.circe.parser.parse
import io.opentelemetry.api.common.{AttributeKey, Attributes}
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.metrics.`export`.PeriodicMetricReader
import io.opentelemetry.sdk.resources.Resource as OResource
import munit.CatsEffectSuite
import oac4s.{CounterAlgebra, HistogramAlgebra}
import oac4s.alerts.testkit.{TestAlertRuntime, TestCounterAlgebra, TestHistogramAlgebra}
import oac4s.otel4s.{Otel4sCounterAlgebra, Otel4sHistogramAlgebra}
import oac4s.promql.PrometheusNaming
import org.testcontainers.DockerClientFactory
import org.testcontainers.grafana.LgtmStackContainer
import org.typelevel.otel4s.oteljava.OtelJava
import java.net.{URI, URLEncoder}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit
import scala.concurrent.duration.*

/** End-to-end against a single `grafana/otel-lgtm` container (OTel collector + Prometheus + Grafana, pre-wired).
  * Alert rules rendered with the Grafana Foundation SDK are provisioned into Grafana, metrics are emitted through
  * the core CounterAlgebra (otel4s -> OTLP -> collector -> Prometheus), and we assert which alerts Grafana fires.
  * The test only talks to the container's OTLP endpoint and to Grafana.
  *
  * Requires Docker; skipped otherwise.
  */
class GrafanaAlertsE2ESuite extends CatsEffectSuite:
  override val munitIOTimeout: Duration = 5.minutes

  private val LgtmImage = "grafana/otel-lgtm:0.40.0"
  private val Docker    = new munit.Tag("docker")

  /** UID of the Prometheus data source that otel-lgtm provisions. */
  private val DatasourceUid = "prometheus"
  private val FolderUid     = "oac4s"
  private val Group         = "billing"

  // Refund handler gets its own alert ids so its (non-)firing can be asserted in isolation.
  private val alerts = BillingAlerts.all ++ List(
    BillingAlerts.failureRate(Handler.RefundEventHandler, id = "refund-webhook-failure-rate"),
    LatencyAlerts.slow(Handler.RefundEventHandler, id = "refund-webhook-slow")
  ) ++ LatencyAlerts.all

  // Grafana evaluates on a 10s base tick; group intervals must be a multiple of it.
  private val renderer =
    GrafanaAlertRenderer(GrafanaDatasource.Prometheus(DatasourceUid), folderUid = FolderUid, interval = 10.seconds)

  private val invOk = List(
    WebhookHandlerResult.handler := Handler.InvoiceEventHandler,
    WebhookHandlerResult.outcome := Outcome.Ok
  )
  private val invErr = List(
    WebhookHandlerResult.handler    := Handler.InvoiceEventHandler,
    WebhookHandlerResult.outcome    := Outcome.Failed,
    WebhookHandlerResult.errorClass := ErrorClass.ConversionErrors
  )
  private val invOth = List(
    WebhookHandlerResult.handler    := Handler.InvoiceEventHandler,
    WebhookHandlerResult.outcome    := Outcome.Failed,
    WebhookHandlerResult.errorClass := ErrorClass.Timeout
  )
  private val refErr = List(
    WebhookHandlerResult.handler    := Handler.RefundEventHandler,
    WebhookHandlerResult.outcome    := Outcome.Failed,
    WebhookHandlerResult.errorClass := ErrorClass.Timeout
  )
  private val sets = List(invOk, invErr, invOth, refErr)

  /** `(alert_id, severity)` pairs expected to fire. */
  private val expected = Set(
    "invoice-webhook-failure-rate"      -> "warning",
    "invoice-webhook-failure-rate"      -> "critical",
    "invoice-webhook-conversion-errors" -> "critical",
    "invoice-webhook-p99"               -> "warning",
    "invoice-webhook-p99"               -> "critical",
    "invoice-webhook-slow"              -> "critical",
    "invoice-webhook-mean"              -> "critical"
  )

  private val invLat = List(WebhookHandlerDuration.handler := Handler.InvoiceEventHandler)
  private val refLat = List(WebhookHandlerDuration.handler := Handler.RefundEventHandler)

  /** One fast observation per handler, so Prometheus has a first sample for `increase()` to start from. The testkit
    * sees it too; the scenario's outcome doesn't depend on whether it is counted.
    */
  private def latencyBaseline[F[_]: cats.Monad](hal: HistogramAlgebra[F])(h: hal.Histogram[WebhookHandlerDuration.type, Double]): F[Unit] =
    List(invLat, refLat).traverse_(l => hal.record(h, 0.05, l*))

  /** The scenario's emissions, written once against the core algebras so Grafana and the testkit see the same. */
  private def emitScenario[F[_]: cats.Monad](alg: CounterAlgebra[F], hal: HistogramAlgebra[F])(
      ctr: alg.Counter[WebhookHandlerResult.type, Long],
      h: hal.Histogram[WebhookHandlerDuration.type, Double]
  ): F[Unit] =
    for
      // Invoice: 40 events, 20 failed (8 conversion errors) -> 50% failure rate, above the 20-event cutoff.
      _ <- alg.add(ctr, 20L, invOk*)
      _ <- alg.add(ctr, 8L, invErr*)
      _ <- alg.add(ctr, 12L, invOth*)
      // Refund: 100% failure but only 5 events -> below cutoff, must not fire.
      _ <- alg.add(ctr, 5L, refErr*)
      // Invoice latency: 10 x 50ms, 10 x 3s -> p99 in (1s, 5s] (~4.9s), 50% slower than 300ms, mean ~1.5s.
      _ <- List.fill(10)(0.05).traverse_(v => hal.record(h, v, invLat*))
      _ <- List.fill(10)(3.0).traverse_(v => hal.record(h, v, invLat*))
      // Refund latency: all fast -> nothing slower than 300ms.
      _ <- List.fill(5)(0.05).traverse_(v => hal.record(h, v, refLat*))
    yield ()

  /** Firing set predicted by the in-memory testkit. */
  private def testkitFiring: IO[Set[(String, String)]] =
    for
      rt  <- TestAlertRuntime.manual[IO](alerts)
      alg  = TestCounterAlgebra[IO](rt.recorder)
      hal  = TestHistogramAlgebra[IO](rt.recorder)
      ctr <- alg.counter(WebhookHandlerResult)
      h   <- hal.histogram(WebhookHandlerDuration)
      _   <- latencyBaseline(hal)(h)
      _   <- emitScenario(alg, hal)(ctr, h)
      _   <- rt.advance(1.minute)
      f   <- rt.firing
    yield f.map((id, sev) => id -> sev.toString.toLowerCase)

  test("testkit predicts the expected alerts for the e2e scenario (no Docker)"):
    testkitFiring.assertEquals(expected)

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

  /** Java SDK pushing OTLP/HTTP into the stack's collector; flushes are triggered explicitly. */
  private def sdk(otlpHttpUrl: String): Resource[IO, OpenTelemetrySdk] =
    Resource.make(IO.delay {
      val exporter = OtlpHttpMetricExporter.builder().setEndpoint(s"$otlpHttpUrl/v1/metrics").build()
      val reader   = PeriodicMetricReader.builder(exporter).setInterval(java.time.Duration.ofHours(1)).build()
      val provider = SdkMeterProvider.builder()
        .setResource(OResource.getDefault.merge(OResource.create(Attributes.of(AttributeKey.stringKey("service.name"), "billing-service"))))
        .registerMetricReader(reader)
        .build()
      OpenTelemetrySdk.builder().setMeterProvider(provider).build()
    })(s => IO.blocking(s.shutdown().join(10, TimeUnit.SECONDS)).void)

  private def flush(s: OpenTelemetrySdk): IO[Unit] =
    IO.blocking {
      val r = s.getSdkMeterProvider.forceFlush().join(10, TimeUnit.SECONDS)
      assert(r.isSuccess, "OTLP export to the collector failed")
    }

  private val http = HttpClient.newHttpClient()
  private val auth = "Basic " + Base64.getEncoder.encodeToString("admin:admin".getBytes(StandardCharsets.UTF_8))

  private def send(req: HttpRequest.Builder): IO[HttpResponse[String]] =
    IO.blocking(http.send(req.header("Authorization", auth).build(), HttpResponse.BodyHandlers.ofString()))

  private def getJson(url: String): IO[Json] =
    send(HttpRequest.newBuilder(URI.create(url))).flatMap { r =>
      IO.fromEither(parse(r.body).leftMap(e => new RuntimeException(s"GET $url: HTTP ${r.statusCode}: ${r.body}", e)))
    }

  private def assert2xx(what: String)(r: HttpResponse[String]): Unit =
    assert(r.statusCode / 100 == 2, s"$what failed: HTTP ${r.statusCode}: ${r.body}")

  /** Folder plus rule group, through Grafana's HTTP provisioning API with the SDK-rendered JSON as-is. */
  private def provision(grafanaUrl: String): IO[Unit] =
    for
      folder <- send(
        HttpRequest.newBuilder(URI.create(s"$grafanaUrl/api/folders"))
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(s"""{"uid":"$FolderUid","title":"oac4s"}"""))
      )
      _ = assert2xx("folder creation")(folder)
      group <- send(
        HttpRequest.newBuilder(URI.create(s"$grafanaUrl/api/v1/provisioning/folder/$FolderUid/rule-groups/$Group"))
          .header("Content-Type", "application/json")
          .header("X-Disable-Provenance", "true")
          .PUT(HttpRequest.BodyPublishers.ofString(renderer.renderJson(Group, alerts)))
      )
      _ = assert2xx("rule group provisioning")(group)
      // Read back: Grafana stored every rule we rendered.
      stored <- getJson(s"$grafanaUrl/api/v1/provisioning/folder/$FolderUid/rule-groups/$Group")
      _ = assertEquals(
        stored.hcursor.downField("rules").values.map(_.size),
        Some(alerts.map(_.thresholds.size).sum),
        stored.noSpaces
      )
    yield ()

  /** Number of series named `series`, queried through Grafana's proxy to the Prometheus data source. */
  private def seriesCount(grafanaUrl: String, series: String): IO[Option[Int]] =
    getJson(
      s"$grafanaUrl/api/datasources/proxy/uid/$DatasourceUid/api/v1/query?query=" +
        URLEncoder.encode(series, StandardCharsets.UTF_8)
    ).map(_.hcursor.downField("data").downField("result").values.map(_.size))

  /** Set of `(alert_id, severity)` Grafana currently has firing. */
  private def firing(grafanaUrl: String): IO[Set[(String, String)]] =
    getJson(s"$grafanaUrl/api/prometheus/grafana/api/v1/alerts").map { j =>
      j.hcursor.downField("data").downField("alerts").values.toList.flatten.flatMap { a =>
        val c = a.hcursor
        for
          state <- c.downField("state").as[String].toOption
          if state.toLowerCase.startsWith("alerting") || state.equalsIgnoreCase("firing")
          id  <- c.downField("labels").downField("alert_id").as[String].toOption
          sev <- c.downField("labels").downField("severity").as[String].toOption
        yield id -> sev
      }.toSet
    }

  private def eventually[A](timeout: FiniteDuration)(check: IO[A])(ok: A => Boolean): IO[A] =
    IO.monotonic.map(_ + timeout).flatMap { end =>
      def loop: IO[A] = check.flatMap { a =>
        if ok(a) then IO.pure(a)
        else IO.monotonic.flatMap(now => if now > end then IO.pure(a) else IO.sleep(1.second) >> loop)
      }
      loop
    }

  test("SDK-rendered rules provision into Grafana and fire on emitted metrics".tag(Docker)):
    assume(dockerAvailable, "Docker is not available")
    lgtm.use { c =>
      val grafanaUrl = c.getGrafanaHttpUrl
      for
        _ <- provision(grafanaUrl)
        _ <- sdk(c.getOtlpHttpUrl).use { jsdk =>
          for
            otel  <- OtelJava.fromJOpenTelemetry[IO](jsdk)
            meter <- otel.meterProvider.get("billing-service")
            alg    = Otel4sCounterAlgebra[IO](meter)
            hal    = Otel4sHistogramAlgebra[IO](meter)
            ctr   <- alg.counter(WebhookHandlerResult) // same definitions the alerts are built on
            h     <- hal.histogram(WebhookHandlerDuration)
            // Baseline samples so increase() has two points per series; wait until they reached Prometheus.
            _ <- sets.traverse_(a => alg.add(ctr, 0L, a*))
            _ <- latencyBaseline(hal)(h)
            _ <- flush(jsdk)
            n <- eventually(30.seconds)(seriesCount(grafanaUrl, PrometheusNaming.counterName(WebhookHandlerResult)))(_.contains(sets.size))
            _  = assertEquals(n, Some(sets.size), "metric naming mismatch or baseline not ingested")
            hn <- eventually(30.seconds)(seriesCount(grafanaUrl, PrometheusNaming.eventsName(WebhookHandlerDuration)))(_.contains(2))
            _  = assertEquals(hn, Some(2), "histogram naming mismatch or baseline not ingested")
            // The le label format the fraction-above query relies on.
            le <- seriesCount(grafanaUrl, s"""${PrometheusNaming.histogramName(WebhookHandlerDuration)}_bucket{le="${PrometheusNaming.leValue(0.3)}"}""")
            _  = assertEquals(le, Some(2), "le label format mismatch")
            _ <- emitScenario(alg, hal)(ctr, h)
            _ <- flush(jsdk)
          yield ()
        }
        fired     <- eventually(90.seconds)(firing(grafanaUrl))(expected.subsetOf)
        _          = assertEquals(fired, expected)
        predicted <- testkitFiring
        _          = assertEquals(predicted, fired, "testkit and Grafana disagree")
      yield ()
    }
