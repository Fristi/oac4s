package oac4s.alerts.prometheus

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import io.circe.Json
import io.circe.yaml.parser
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.metrics.`export`.PeriodicMetricReader
import io.opentelemetry.sdk.resources.Resource as OResource
import io.opentelemetry.api.common.Attributes
import munit.CatsEffectSuite
import oac4s.CounterAlgebra
import oac4s.alerts.testkit.{TestAlertRuntime, TestCounterAlgebra}
import oac4s.otel4s.Otel4sCounterAlgebra
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.MountableFile
import org.typelevel.otel4s.oteljava.OtelJava
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import scala.concurrent.duration.*

/** End-to-end: rules rendered from the alert model are loaded into a real Prometheus, metrics are emitted through
  * the core CounterAlgebra (otel4s -> OTLP -> Prometheus), and we assert which alerts fire.
  *
  * Requires Docker; skipped otherwise.
  */
class PrometheusAlertsE2ESuite extends CatsEffectSuite:
  override val munitIOTimeout: Duration = 3.minutes

  private val PrometheusImage = "prom/prometheus:v3.5.0"
  private val Docker          = new munit.Tag("docker")

  // Refund handler gets its own alert ids so its (non-)firing can be asserted in isolation.
  private val alerts = BillingAlerts.all ++ List(
    BillingAlerts.failureRate(Handler.RefundEventHandler, id = "refund-webhook-failure-rate")
  )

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
  private val sets   = List(invOk, invErr, invOth, refErr)

  private val expected = Set(
    "invoice_webhook_failure_rate"      -> "warning",
    "invoice_webhook_failure_rate"      -> "critical",
    "invoice_webhook_conversion_errors" -> "critical"
  )

  /** The scenario's emissions, written once against the core algebra so Prometheus and the testkit see the same. */
  private def emitScenario[F[_]: cats.Monad](alg: CounterAlgebra[F])(ctr: alg.Counter[WebhookHandlerResult.type, Long]): F[Unit] =
    for
      // Invoice: 40 events, 20 failed (8 conversion errors) -> 50% failure rate, above the 20-event cutoff.
      _ <- alg.add(ctr, 20L, invOk*)
      _ <- alg.add(ctr, 8L, invErr*)
      _ <- alg.add(ctr, 12L, invOth*)
      // Refund: 100% failure but only 5 events -> below cutoff, must not fire.
      _ <- alg.add(ctr, 5L, refErr*)
    yield ()

  /** Firing set predicted by the in-memory testkit, in Prometheus' `(alertname, severity)` form. */
  private def testkitFiring: IO[Set[(String, String)]] =
    for
      rt  <- TestAlertRuntime.manual[IO](alerts)
      alg  = TestCounterAlgebra[IO](rt.recorder)
      ctr <- alg.counter(WebhookHandlerResult)
      _   <- emitScenario(alg)(ctr)
      _   <- rt.advance(1.minute)
      f   <- rt.firing
    yield f.map((id, sev) => PrometheusNaming.alertName(id) -> sev.toString.toLowerCase)

  test("testkit predicts the expected alerts for the e2e scenario (no Docker)"):
    testkitFiring.assertEquals(expected)

  private def dockerAvailable: Boolean =
    try DockerClientFactory.instance().isDockerAvailable
    catch case _: Throwable => false

  private def prometheus: Resource[IO, GenericContainer[?]] =
    Resource.make(IO.blocking {
      val dir   = Files.createTempDirectory("oac4s-prom")
      val rules = PrometheusRenderer.writeTo(dir.resolve("rules.yml"), "billing", alerts)
      val cfg   = Files.writeString(
        dir.resolve("prometheus.yml"),
        """global:
          |  evaluation_interval: 1s
          |rule_files:
          |  - /etc/prometheus/rules.yml
          |""".stripMargin
      )
      val c = new GenericContainer(PrometheusImage)
      c.withExposedPorts(9090)
      c.withCopyFileToContainer(MountableFile.forHostPath(rules), "/etc/prometheus/rules.yml")
      c.withCopyFileToContainer(MountableFile.forHostPath(cfg), "/etc/prometheus/prometheus.yml")
      c.withCommand(
        "--config.file=/etc/prometheus/prometheus.yml",
        "--storage.tsdb.path=/prometheus",
        "--web.enable-otlp-receiver"
      )
      c.waitingFor(Wait.forHttp("/-/ready").forPort(9090))
      c.start()
      c: GenericContainer[?]
    })(c => IO.blocking(c.stop()))

  /** Java SDK pushing OTLP/HTTP straight into Prometheus; flushes are triggered explicitly. */
  private def sdk(baseUrl: String): Resource[IO, OpenTelemetrySdk] =
    Resource.make(IO.delay {
      val exporter = OtlpHttpMetricExporter.builder().setEndpoint(s"$baseUrl/api/v1/otlp/v1/metrics").build()
      val reader   = PeriodicMetricReader.builder(exporter).setInterval(java.time.Duration.ofHours(1)).build()
      val provider = SdkMeterProvider.builder()
        .setResource(OResource.getDefault.merge(OResource.create(Attributes.of(
          io.opentelemetry.api.common.AttributeKey.stringKey("service.name"), "billing-service"))))
        .registerMetricReader(reader)
        .build()
      OpenTelemetrySdk.builder().setMeterProvider(provider).build()
    })(s => IO.blocking(s.shutdown().join(10, java.util.concurrent.TimeUnit.SECONDS)).void)

  private def flush(s: OpenTelemetrySdk): IO[Unit] =
    IO.blocking {
      val r = s.getSdkMeterProvider.forceFlush().join(10, java.util.concurrent.TimeUnit.SECONDS)
      assert(r.isSuccess, "OTLP export to Prometheus failed")
    }

  private val http = HttpClient.newHttpClient()

  private def getJson(url: String): IO[Json] =
    IO.blocking(http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString()))
      .flatMap(r => IO.fromEither(parser.parse(r.body)))

  /** Set of (alertname, severity) currently firing. */
  private def firing(baseUrl: String): IO[Set[(String, String)]] =
    getJson(s"$baseUrl/api/v1/alerts").map { j =>
      j.hcursor.downField("data").downField("alerts").values.toList.flatten.flatMap { a =>
        val c = a.hcursor
        for
          state <- c.downField("state").as[String].toOption if state == "firing"
          name  <- c.downField("labels").downField("alertname").as[String].toOption
          sev   <- c.downField("labels").downField("severity").as[String].toOption
        yield name -> sev
      }.toSet
    }

  private def eventually[A](timeout: FiniteDuration)(check: IO[A])(ok: A => Boolean): IO[A] =
    val deadline = IO.monotonic.map(_ + timeout)
    deadline.flatMap { end =>
      def loop: IO[A] = check.flatMap { a =>
        if ok(a) then IO.pure(a)
        else IO.monotonic.flatMap(now => if now > end then IO.pure(a) else IO.sleep(1.second) >> loop)
      }
      loop
    }

  test("rendered rules load into Prometheus and fire on emitted metrics".tag(Docker)):
    assume(dockerAvailable, "Docker is not available")
    prometheus.use { c =>
      val baseUrl = s"http://${c.getHost}:${c.getMappedPort(9090)}"
      for
        check <- IO.blocking(c.execInContainer("promtool", "check", "rules", "/etc/prometheus/rules.yml"))
        _      = assertEquals(check.getExitCode, 0, check.getStdout + check.getStderr)
        _ <- sdk(baseUrl).use { jsdk =>
          for
            otel <- OtelJava.fromJOpenTelemetry[IO](jsdk)
            meter <- otel.meterProvider.get("billing-service")
            alg    = Otel4sCounterAlgebra[IO](meter)
            ctr   <- alg.counter(WebhookHandlerResult) // same definition the alerts are built on
            // Baseline sample at 0 so increase() has two points per series.
            _ <- sets.traverse_(a => alg.add(ctr, 0L, a*))
            _ <- flush(jsdk)
            _ <- IO.sleep(2.seconds)
            _ <- emitScenario(alg)(ctr)
            _ <- flush(jsdk)
          yield ()
        }
        series <- getJson(
          s"$baseUrl/api/v1/query?query=" +
            URLEncoder.encode(PrometheusNaming.counterName(WebhookHandlerResult), StandardCharsets.UTF_8)
        )
        _ = assertEquals(
          series.hcursor.downField("data").downField("result").values.map(_.size),
          Some(4),
          s"metric naming mismatch: $series"
        )
        fired     <- eventually(30.seconds)(firing(baseUrl))(expected.subsetOf)
        _          = assertEquals(fired, expected)
        predicted <- testkitFiring
        _          = assertEquals(predicted, fired, "testkit and Prometheus disagree")
      yield ()
    }
