package oac4s.coulomb

import _root_.coulomb.*
import _root_.coulomb.syntax.*
import _root_.coulomb.units.info.Byte
import _root_.coulomb.units.info.prefixes.Kibi
import _root_.coulomb.units.si.prefixes.{Kilo, Milli}
import _root_.coulomb.units.si.Second
import cats.effect.IO
import munit.CatsEffectSuite
import oac4s.{Buckets, CounterDef, HistogramDef}
import oac4s.otel4s.{Otel4sCounterAlgebra, Otel4sHistogramAlgebra}
import org.typelevel.otel4s.oteljava.testkit.metrics.MetricsTestkit
import scala.jdk.CollectionConverters.*

object ResponseSize extends CounterDef[Quantity[Long, Byte]]("http.response.size", CoulombKinds.long[Byte]("By"))
object BusyTime     extends CounterDef[Quantity[Double, Milli * Second]]("worker.busy", CoulombKinds.double[Milli * Second]("ms"))
object Latency
    extends HistogramDef[Quantity[Double, Second]](
      "http.duration",
      Buckets.unsafeFrom(CoulombKinds.double[Second]("s"))(0.05.withUnit[Second], 0.25.withUnit[Second], 1.0.withUnit[Second])
    )

class CoulombKindsSuite extends CatsEffectSuite:
  test("bytes in any information unit are converted to the counter's unit"):
    MetricsTestkit.inMemory[IO]().use { kit =>
      for
        meter  <- kit.meterProvider.get("test")
        alg     = Otel4sCounterAlgebra[IO](meter)
        c      <- alg.unsafeCounter(ResponseSize)
        _      <- alg.add(c, 48L.withUnit[Byte])
        _      <- alg.add(c, 2L.withUnit[Kilo * Byte])
        _      <- alg.add(c, 1.0.withUnit[Kibi * Byte])
        points <- kit.collectMetrics
      yield
        val m = points.find(_.getName == "http.response.size").get
        assertEquals(m.getUnit, "By")
        assertEquals(m.getLongSumData.getPoints.asScala.head.getValue, 48L + 2000L + 1024L)
    }

  test("durations are recorded in the counter's unit"):
    MetricsTestkit.inMemory[IO]().use { kit =>
      for
        meter  <- kit.meterProvider.get("test")
        alg     = Otel4sCounterAlgebra[IO](meter)
        c      <- alg.unsafeCounter(BusyTime)
        _      <- alg.add(c, 1.5.withUnit[Second])
        _      <- alg.add(c, 250L.withUnit[Milli * Second])
        points <- kit.collectMetrics
      yield
        val m = points.find(_.getName == "worker.busy").get
        assertEquals(m.getUnit, "ms")
        assertEqualsDouble(m.getDoubleSumData.getPoints.asScala.head.getValue, 1750.0, 1e-9)
    }

  test("a counter rejects quantities of another dimension"):
    assert(compileErrors(
      "(alg: Otel4sCounterAlgebra[IO], c: alg.Counter[ResponseSize.type, Quantity[Long, Byte]]) => alg.add(c, 2L.withUnit[Second])"
    ).nonEmpty)

  test("histograms accept observations in any convertible unit"):
    MetricsTestkit.inMemory[IO]().use { kit =>
      for
        meter  <- kit.meterProvider.get("test")
        alg     = Otel4sHistogramAlgebra[IO](meter)
        h      <- alg.unsafeHistogram(Latency)
        _      <- alg.record(h, 100L.withUnit[Milli * Second])
        _      <- alg.record(h, 2.0.withUnit[Second])
        points <- kit.collectMetrics
      yield
        val pt = points.find(_.getName == "http.duration").get.getHistogramData.getPoints.asScala.head
        assertEquals(pt.getCounts.asScala.map(_.longValue).toList, List(0L, 1L, 0L, 1L))
        assertEqualsDouble(pt.getSum, 2.1, 1e-9)
    }

  test("a histogram rejects observations of another dimension"):
    assert(compileErrors(
      "(alg: Otel4sHistogramAlgebra[IO], h: alg.Histogram[Latency.type, Quantity[Double, Second]]) => alg.record(h, 2L.withUnit[Byte])"
    ).nonEmpty)

  test("Long quantities round halves away from zero, so opposite amounts cancel"):
    val accepts = summon[oac4s.Accepts[Quantity[Long, Byte], Quantity[Double, Byte]]]
    assertEquals(accepts(2.5.withUnit[Byte]).value, 3L)
    assertEquals(accepts((-2.5).withUnit[Byte]).value, -3L)
