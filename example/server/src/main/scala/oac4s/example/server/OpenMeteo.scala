package oac4s.example.server

import cats.effect.{IO, Resource}
import io.circe.Decoder
import org.http4s.{Uri, Method, Request}
import org.http4s.circe.CirceEntityDecoder.*
import org.http4s.client.Client
import org.http4s.ember.client.EmberClientBuilder
import org.typelevel.keypool.{KeyPool, Reusable}
import org.typelevel.keypool.otel4s.Otel4sMetrics
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.metrics.MeterProvider
import scala.concurrent.duration.*

/** Current weather from open-meteo.com's forecast API. */
final case class Current(temperature_2m: Double, wind_speed_10m: Double) derives Decoder
final case class Forecast(latitude: Double, longitude: Double, current: Current) derives Decoder

enum City(val latitude: Double, val longitude: Double):
  case Amsterdam extends City(52.37, 4.89)
  case Berlin    extends City(52.52, 13.41)
  case London    extends City(51.51, -0.13)
  case Madrid    extends City(40.42, -3.70)
  case Paris     extends City(48.86, 2.35)
  case Rome      extends City(41.90, 12.50)

/** A minimal open-meteo.com client. */
trait OpenMeteo:
  def current(city: City): IO[Forecast]

object OpenMeteo:
  private val authority = Uri.Authority(host = Uri.RegName("api.open-meteo.com"))
  private val forecast  = Uri(scheme = Some(Uri.Scheme.https), authority = Some(authority), path = Uri.Path.unsafeFromString("/v1/forecast"))

  /** Pools ember clients in a keypool instrumented with keypool-otel4s, under `pool.name="open-meteo"`.
    *
    * Ember builds its own connection pool internally and gives no access to its metrics, so each pooled resource is an
    * ember client limited to one connection: borrowing a client is borrowing a connection. Ember connects lazily, so
    * `keypool.resource.create.duration` measures creating the client, not the TCP and TLS handshake.
    */
  def resource(using MeterProvider[IO]): Resource[IO, OpenMeteo] =
    val metrics = Otel4sMetrics.provider[IO](Otel4sMetrics.Config.default.addConstAttributes(Attribute("pool.name", "open-meteo")))
    KeyPool
      .Builder[IO, Uri.Authority, Client[IO]]((_: Uri.Authority) =>
        EmberClientBuilder.default[IO].withMaxTotal(1).withMaxPerKey(_ => 1).withTimeout(10.seconds).build
      )
      .withMaxPerKey(_ => 4)
      .withMaxTotal(4) // limits concurrent borrows; maxPerKey only caps the idle clients kept per key
      .withIdleTimeAllowedInPool(30.seconds)
      .withMetricsProvider(metrics)
      .build
      .map { pool =>
        new OpenMeteo:
          def current(city: City): IO[Forecast] =
            val uri = forecast.withQueryParams(Map(
              "latitude"  -> city.latitude.toString,
              "longitude" -> city.longitude.toString,
              "current"   -> "temperature_2m,wind_speed_10m"
            ))
            pool.take(authority).use { m =>
              // A failed client may hold a broken connection: drop it instead of returning it to the pool.
              m.value.expect[Forecast](Request[IO](Method.GET, uri)).onError(_ => m.canBeReused.set(Reusable.DontReuse))
            }
      }
