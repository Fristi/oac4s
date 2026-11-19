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
import org.testcontainers.DockerClientFactory
import org.testcontainers.grafana.LgtmStackContainer
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit
import scala.concurrent.duration.*

/** A `grafana/otel-lgtm` container (OTel collector + Prometheus + Grafana, pre-wired) and the clients to talk to it:
  * OTLP for metrics, Grafana's HTTP API for everything else.
  */
object LgtmStack:
  val Image = "grafana/otel-lgtm:0.40.0"

  /** UID of the Prometheus data source that otel-lgtm provisions. */
  val DatasourceUid = "prometheus"

  def dockerAvailable: Boolean =
    try DockerClientFactory.instance().isDockerAvailable
    catch case _: Throwable => false

  def container: Resource[IO, LgtmStackContainer] =
    Resource.make(IO.blocking {
      val c = new LgtmStackContainer(Image)
      c.withStartupTimeout(java.time.Duration.ofMinutes(3))
      c.start()
      c
    })(c => IO.blocking(c.stop()))

  /** Java SDK pushing OTLP/HTTP into the stack's collector every `exportEvery`, like an application would. */
  def sdk(otlpHttpUrl: String, serviceName: String, exportEvery: FiniteDuration): Resource[IO, OpenTelemetrySdk] =
    Resource.make(IO.delay {
      val exporter = OtlpHttpMetricExporter.builder().setEndpoint(s"$otlpHttpUrl/v1/metrics").build()
      val reader = PeriodicMetricReader.builder(exporter).setInterval(java.time.Duration.ofMillis(exportEvery.toMillis)).build()
      val provider = SdkMeterProvider.builder()
        .setResource(OResource.getDefault.merge(OResource.create(Attributes.of(AttributeKey.stringKey("service.name"), serviceName))))
        .registerMetricReader(reader)
        .build()
      OpenTelemetrySdk.builder().setMeterProvider(provider).build()
    })(s => IO.blocking(s.shutdown().join(10, TimeUnit.SECONDS)).void)

  /** Exports now. The periodic reader fails a flush while its own export is in flight ("exporter busy"), so a
    * failed flush is retried a few times before giving up.
    */
  def flush(s: OpenTelemetrySdk, attempts: Int = 10): IO[Unit] =
    IO.blocking(s.getSdkMeterProvider.forceFlush().join(10, TimeUnit.SECONDS)).flatMap { r =>
      if r.isSuccess then IO.unit
      else if attempts > 1 then IO.sleep(500.millis) *> flush(s, attempts - 1)
      else IO.raiseError(RuntimeException("OTLP export to the collector failed"))
    }

/** Grafana's HTTP API with the stack's default admin credentials. */
final class GrafanaHttp(val baseUrl: String):
  private val http = HttpClient.newHttpClient()
  private val auth = "Basic " + Base64.getEncoder.encodeToString("admin:admin".getBytes(StandardCharsets.UTF_8))

  def send(req: HttpRequest.Builder): IO[HttpResponse[String]] =
    IO.blocking(http.send(req.header("Authorization", auth).build(), HttpResponse.BodyHandlers.ofString()))

  def getJson(path: String): IO[Json] =
    send(HttpRequest.newBuilder(URI.create(baseUrl + path))).flatMap { r =>
      IO.fromEither(parse(r.body).leftMap(e => RuntimeException(s"GET $path: HTTP ${r.statusCode}: ${r.body}", e)))
    }

  def sendJson(method: String, path: String, body: String, headers: (String, String)*): IO[Unit] =
    val req = headers.foldLeft(
      HttpRequest.newBuilder(URI.create(baseUrl + path))
        .header("Content-Type", "application/json")
        .method(method, HttpRequest.BodyPublishers.ofString(body))
    )((r, h) => r.header(h._1, h._2))
    send(req).flatMap { r =>
      IO.raiseUnless(r.statusCode / 100 == 2)(RuntimeException(s"$method $path: HTTP ${r.statusCode}: ${r.body}"))
    }
