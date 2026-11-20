package oac4s.otel4s

import cats.effect.IO
import munit.CatsEffectSuite
import oac4s.{CounterDef, LabelCodec, ValueKind}
import org.typelevel.otel4s.oteljava.testkit.metrics.MetricsTestkit
import scala.jdk.CollectionConverters.*

enum Route derives LabelCodec:
  case Home, Checkout

object Requests extends CounterDef[Long]("http.requests", ValueKind.LongKind, Some("Requests")):
  val route = label[Route]("route")

object Other extends CounterDef[Long]("other", ValueKind.LongKind):
  val route = label[Route]("route")

class Otel4sCounterAlgebraSuite extends CatsEffectSuite:
  test("counter from a CounterDef uses its name, description and typed labels"):
    MetricsTestkit.inMemory[IO]().use { kit =>
      for
        meter  <- kit.meterProvider.get("test")
        alg     = Otel4sCounterAlgebra[IO](meter)
        c      <- alg.unsafeCounter(Requests)
        _      <- alg.add(c, 2L, Requests.route := Route.Home)
        _      <- alg.inc(c, Requests.route := Route.Home)
        points <- kit.collectMetrics
      yield
        val m  = points.find(_.getName == "http.requests").get
        assertEquals(m.getDescription, "Requests")
        val pt = m.getLongSumData.getPoints.asScala.head
        assertEquals(pt.getValue, 3L)
        assertEquals(pt.getAttributes.asMap.asScala.map((k, v) => k.getKey -> v.toString).toMap, Map("route" -> "Home"))
    }

  test("counters only accept labels of their own definition"):
    assert(compileErrors(
      "(c: Otel4sCounter[IO, Requests.type, Long], alg: Otel4sCounterAlgebra[IO]) => alg.add(c, 1L, Other.route := Route.Home)"
    ).nonEmpty)
    assert(compileErrors(
      "(c: Otel4sCounter[IO, Requests.type, Long], alg: Otel4sCounterAlgebra[IO]) => alg.add(c, 1L, \"route\" -> \"/anything\")"
    ).nonEmpty)
