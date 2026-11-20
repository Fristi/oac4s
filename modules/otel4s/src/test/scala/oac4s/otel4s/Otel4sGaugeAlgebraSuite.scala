package oac4s.otel4s

import cats.effect.IO
import munit.CatsEffectSuite
import oac4s.{GaugeDef, UpDownCounterDef, ValueKind}
import org.typelevel.otel4s.oteljava.testkit.metrics.MetricsTestkit
import scala.jdk.CollectionConverters.*

object QueueDepth extends GaugeDef[Double]("queue.depth", ValueKind.DoubleKind, Some("Depth"), Some("{item}")):
  val route = label[Route]("route")

object ActiveRequests extends UpDownCounterDef[Long]("http.active", ValueKind.LongKind, Some("Active")):
  val route = label[Route]("route")

class Otel4sGaugeAlgebraSuite extends CatsEffectSuite:
  test("gauge keeps the last value per label set and is re-exported on every collection"):
    MetricsTestkit.inMemory[IO]().use { kit =>
      for
        meter  <- kit.meterProvider.get("test")
        alg     = Otel4sGaugeAlgebra[IO](meter)
        g      <- alg.unsafeGauge(QueueDepth)
        _      <- alg.record(g, 3.0, QueueDepth.route := Route.Home)
        _      <- alg.record(g, 7, QueueDepth.route := Route.Home)
        first  <- kit.collectMetrics
        second <- kit.collectMetrics
      yield
        val m = first.find(_.getName == "queue.depth").get
        assertEquals(m.getDescription, "Depth")
        assertEquals(m.getUnit, "{item}")
        val pt = m.getDoubleGaugeData.getPoints.asScala.head
        assertEqualsDouble(pt.getValue, 7.0, 0)
        assertEquals(pt.getAttributes.asMap.asScala.map((k, v) => k.getKey -> v.toString).toMap, Map("route" -> "Home"))
        val again = second.find(_.getName == "queue.depth").get
        assertEqualsDouble(again.getDoubleGaugeData.getPoints.asScala.head.getValue, 7.0, 0)
    }

  test("up-down counter sums positive and negative amounts"):
    MetricsTestkit.inMemory[IO]().use { kit =>
      for
        meter  <- kit.meterProvider.get("test")
        alg     = Otel4sUpDownCounterAlgebra[IO](meter)
        c      <- alg.unsafeUpDownCounter(ActiveRequests)
        _      <- alg.add(c, 5L, ActiveRequests.route := Route.Home)
        _      <- alg.dec(c, ActiveRequests.route := Route.Home)
        _      <- alg.add(c, -7, ActiveRequests.route := Route.Home)
        _      <- alg.inc(c, ActiveRequests.route := Route.Home)
        points <- kit.collectMetrics
      yield
        val m = points.find(_.getName == "http.active").get
        assertEquals(m.getDescription, "Active")
        assert(!m.getLongSumData.isMonotonic)
        assertEquals(m.getLongSumData.getPoints.asScala.head.getValue, -2L)
    }

  test("gauges and up-down counters only accept labels of their own definition"):
    assert(compileErrors(
      "(g: Otel4sGauge[IO, QueueDepth.type, Double], alg: Otel4sGaugeAlgebra[IO]) => alg.record(g, 1.0, Other.route := Route.Home)"
    ).nonEmpty)
    assert(compileErrors(
      "(c: Otel4sUpDownCounter[IO, ActiveRequests.type, Long], alg: Otel4sUpDownCounterAlgebra[IO]) => alg.add(c, 1L, \"route\" -> \"/x\")"
    ).nonEmpty)
