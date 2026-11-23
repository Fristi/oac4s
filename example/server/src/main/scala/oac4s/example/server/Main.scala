package oac4s.example.server

import _root_.squants.energy.Kilowatts
import _root_.squants.thermal.Celsius
import _root_.squants.time.Nanoseconds
import cats.effect.{IO, IOApp, Ref, Resource}
import cats.effect.std.Random
import cats.syntax.all.*
import com.comcast.ip4s.*
import io.opentelemetry.instrumentation.runtimetelemetry.RuntimeTelemetry
import oac4s.example.metrics.*
import oac4s.otel4s.{Otel4sGaugeAlgebra, Otel4sHistogramAlgebra, Otel4sUpDownCounterAlgebra}
import org.http4s.{HttpRoutes, Response}
import org.http4s.dsl.io.*
import org.http4s.ember.server.EmberServerBuilder
import org.typelevel.otel4s.instrumentation.ce.IORuntimeMetrics
import org.typelevel.otel4s.oteljava.OtelJava
import scala.concurrent.duration.*

/** Exports metrics over OTLP, configured by the `OTEL_*` environment (see `exampleServer` in build.sbt).
  *   - `GET /generator`: records a random generator power reading, and the temperature it heats the generator to
  *   - `GET /mails`: adds a few unprocessed mails to a random mailbox
  *   - `GET /mails/process`: processes a few of the unprocessed mails of a random mailbox
  *   - `GET /weather`: current weather of every [[City]] from open-meteo.com, fetched in parallel through a keypool
  * All are timed into [[HttpRequestDuration]]. JVM runtime metrics (memory, GC, threads, CPU, ...) are exported too,
  * by the OpenTelemetry runtime-telemetry instrumentation; `oac4s.blocks.jvm` defines them. otel4s' `IORuntimeMetrics`
  * exports Cats Effect runtime metrics (CPU starvation, work-stealing thread pool); `oac4s.blocks.catseffect` defines
  * them. The open-meteo client's pool exports the keypool-otel4s metrics that `oac4s.blocks.keypool` defines.
  */
object Main extends IOApp.Simple:
  /** Stops the app with the validation error of an invalid metric definition. */
  private def orFail[A](created: Either[String, IO[A]]): IO[A] =
    created.fold(e => IO.raiseError(IllegalArgumentException(e)), identity)

  def run: IO[Unit] =
    // Runtime telemetry registers its observers on creation and stops on close: keep it open for the app's lifetime.
    OtelJava.autoConfigured[IO]()
      .flatTap(otel => Resource.fromAutoCloseable(IO(RuntimeTelemetry.create(otel.underlying))))
      // Cats Effect runtime metrics (CPU starvation, work-stealing pool) of this app's runtime, for its lifetime too.
      .flatTap(otel => IORuntimeMetrics.register[IO](runtime.metrics, IORuntimeMetrics.Config.default)(using summon, otel.meterProvider))
      .flatMap(otel => OpenMeteo.resource(using otel.meterProvider).tupleLeft(otel))
      .use { (otel, weather) =>
        for
          meter    <- otel.meterProvider.get("oac4s-example")
          random   <- Random.scalaUtilRandom[IO]
          hists     = Otel4sHistogramAlgebra[IO](meter)
          gauges    = Otel4sGaugeAlgebra[IO](meter)
          updowns   = Otel4sUpDownCounterAlgebra[IO](meter)
          latency  <- orFail(hists.histogram(HttpRequestDuration))
          power    <- orFail(hists.histogram(GeneratorPower))
          temp     <- orFail(gauges.gauge(GeneratorTemperature))
          mails    <- orFail(updowns.upDownCounter(UnprocessedMails))
          queued   <- Ref.of[IO, Map[Mailbox, Long]](Map.empty)

          // Times `handle` into the latency histogram; failures become a 500 with status `error`.
          timed = (route: Route) => (handle: IO[Response[IO]]) =>
            for
              start  <- IO.monotonic
              jitter <- random.betweenInt(5, 300)
              res    <- (IO.sleep(jitter.millis) *> handle).handleErrorWith(e => InternalServerError(e.getMessage))
              end    <- IO.monotonic
              status  = if res.status.isSuccess then Status.Ok else Status.Error
              _      <- hists.record(latency, Nanoseconds((end - start).toNanos), HttpRequestDuration.route := route, HttpRequestDuration.status := status)
            yield res

          routes = HttpRoutes.of[IO] {
            case GET -> Root / "generator" =>
              timed(Route.Generator) {
                for
                  kw  <- random.betweenDouble(0, 120)
                  gen <- random.elementOf(Generator.values)
                  _   <- hists.record(power, Kilowatts(kw), GeneratorPower.generator := gen)
                  _   <- gauges.record(temp, Celsius(20 + kw * 0.7), GeneratorTemperature.generator := gen)
                  res <- Ok(f"$gen: $kw%.1f kW")
                yield res
              }
            case GET -> Root / "mails" =>
              timed(Route.Mails) {
                for
                  n   <- random.betweenLong(0, 6)
                  box <- random.elementOf(Mailbox.values)
                  _   <- queued.update(q => q.updated(box, q.getOrElse(box, 0L) + n))
                  _   <- updowns.add(mails, n, UnprocessedMails.mailbox := box)
                  res <- Ok(s"$box: +$n unprocessed")
                yield res
              }
            case GET -> Root / "mails" / "process" =>
              timed(Route.Process) {
                for
                  box <- random.elementOf(Mailbox.values)
                  k   <- random.betweenLong(0, 6)
                  n   <- queued.modify(q => (q.updated(box, (q.getOrElse(box, 0L) - k).max(0L)), k.min(q.getOrElse(box, 0L))))
                  _   <- updowns.add(mails, -n, UnprocessedMails.mailbox := box)
                  res <- Ok(s"$box: -$n processed")
                yield res
              }
            case GET -> Root / "weather" =>
              timed(Route.Weather) {
                // More cities than the pool's 4 clients: some requests wait for a client.
                City.values.toList
                  .parTraverse(c => weather.current(c).map(f => f"$c: ${f.current.temperature_2m}%.1f °C, ${f.current.wind_speed_10m}%.1f km/h"))
                  .flatMap(lines => Ok(lines.mkString(", ")))
              }
          }
          _ <- EmberServerBuilder.default[IO].withHost(host"0.0.0.0").withPort(port"8080")
                 .withHttpApp(routes.orNotFound).build
                 .evalTap(_ => IO.println("Listening on http://localhost:8080 (GET /generator, GET /mails, GET /mails/process, GET /weather)"))
                 .useForever
        yield ()
      }
