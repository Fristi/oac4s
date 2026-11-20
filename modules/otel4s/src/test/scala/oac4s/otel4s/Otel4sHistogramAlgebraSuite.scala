package oac4s.otel4s

import cats.effect.IO
import munit.CatsEffectSuite
import oac4s.{Buckets, HistogramDef, ValueKind}
import org.typelevel.otel4s.oteljava.testkit.metrics.MetricsTestkit
import scala.jdk.CollectionConverters.*

object Latency
    extends HistogramDef[Double]("http.latency", Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("s"))(0.1, 0.5, 1.0), Some("Latency")):
  val route = label[Route]("route")

class Otel4sHistogramAlgebraSuite extends CatsEffectSuite:
  test("histogram from a HistogramDef uses its name, unit, boundaries and typed labels"):
    MetricsTestkit.inMemory[IO]().use { kit =>
      for
        meter  <- kit.meterProvider.get("test")
        alg     = Otel4sHistogramAlgebra[IO](meter)
        h      <- alg.unsafeHistogram(Latency)
        _      <- alg.record(h, 0.05, Latency.route := Route.Home)
        _      <- alg.record(h, 0.7, Latency.route := Route.Home)
        _      <- alg.record(h, 2, Latency.route := Route.Home)
        points <- kit.collectMetrics
      yield
        val m  = points.find(_.getName == "http.latency").get
        assertEquals(m.getDescription, "Latency")
        assertEquals(m.getUnit, "s")
        val pt = m.getHistogramData.getPoints.asScala.head
        assertEquals(pt.getBoundaries.asScala.map(_.doubleValue).toList, List(0.1, 0.5, 1.0))
        assertEquals(pt.getCounts.asScala.map(_.longValue).toList, List(1L, 0L, 1L, 1L))
        assertEqualsDouble(pt.getSum, 2.75, 1e-9)
        assertEquals(pt.getAttributes.asMap.asScala.map((k, v) => k.getKey -> v.toString).toMap, Map("route" -> "Home"))
    }

  test("histograms only accept labels of their own definition"):
    assert(compileErrors(
      "(h: Otel4sHistogram[IO, Latency.type, Double], alg: Otel4sHistogramAlgebra[IO]) => alg.record(h, 1.0, Requests.route := Route.Home)"
    ).nonEmpty)
