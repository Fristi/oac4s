package oac4s.example.server

import _root_.squants.energy.Kilowatts
import _root_.squants.time.Nanoseconds
import cats.effect.{IO, IOApp}
import cats.effect.std.Random
import com.comcast.ip4s.*
import oac4s.example.metrics.*
import oac4s.otel4s.{Otel4sCounterAlgebra, Otel4sHistogramAlgebra}
import org.http4s.{HttpRoutes, Response}
import org.http4s.dsl.io.*
import org.http4s.ember.server.EmberServerBuilder
import org.typelevel.otel4s.oteljava.OtelJava
import scala.concurrent.duration.*

/** Exports metrics over OTLP, configured by the `OTEL_*` environment (see `exampleServer` in build.sbt).
  *   - `GET /generator`: records a random generator power reading
  *   - `GET /mails`: adds a few unprocessed mails to a random mailbox
  * Both are timed into [[HttpRequestDuration]].
  */
object Main extends IOApp.Simple:
  /** Stops the app with the validation error of an invalid metric definition. */
  private def orFail[A](created: Either[String, IO[A]]): IO[A] =
    created.fold(e => IO.raiseError(IllegalArgumentException(e)), identity)

  def run: IO[Unit] =
    OtelJava.autoConfigured[IO]().use { otel =>
      for
        meter    <- otel.meterProvider.get("oac4s-example")
        random   <- Random.scalaUtilRandom[IO]
        counters  = Otel4sCounterAlgebra[IO](meter)
        hists     = Otel4sHistogramAlgebra[IO](meter)
        latency  <- orFail(hists.histogram(HttpRequestDuration))
        power    <- orFail(hists.histogram(GeneratorPower))
        mails    <- orFail(counters.counter(UnprocessedMails))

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
                res <- Ok(f"$gen: $kw%.1f kW")
              yield res
            }
          case GET -> Root / "mails" =>
            timed(Route.Mails) {
              for
                n   <- random.betweenLong(0, 6)
                box <- random.elementOf(Mailbox.values)
                _   <- counters.add(mails, n, UnprocessedMails.mailbox := box)
                res <- Ok(s"$box: +$n unprocessed")
              yield res
            }
        }
        _ <- EmberServerBuilder.default[IO].withHost(host"0.0.0.0").withPort(port"8080")
               .withHttpApp(routes.orNotFound).build
               .evalTap(_ => IO.println("Listening on http://localhost:8080 (GET /generator, GET /mails)"))
               .useForever
      yield ()
    }
