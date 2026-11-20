package oac4s.squants

import _root_.squants.information.{Bytes, Information, Kibibytes}
import _root_.squants.time.{Milliseconds, Seconds, Time}
import cats.effect.IO
import munit.CatsEffectSuite
import oac4s.{Buckets, CounterDef, HistogramDef}
import oac4s.otel4s.{Otel4sCounterAlgebra, Otel4sHistogramAlgebra}
import org.typelevel.otel4s.oteljava.testkit.metrics.MetricsTestkit
import scala.jdk.CollectionConverters.*

object ResponseSize extends CounterDef[Information]("http.response.size", SquantsKinds.long(Bytes, "By"))
object BusyTime     extends CounterDef[Time]("worker.busy", SquantsKinds.double(Seconds, "s"))
object Latency
    extends HistogramDef[Time]("http.duration", Buckets.unsafeFrom(SquantsKinds.double(Seconds, "s"))(Milliseconds(50), Milliseconds(250), Seconds(1)))

class SquantsKindsSuite extends CatsEffectSuite:
  test("information is recorded as whole bytes with unit By"):
    MetricsTestkit.inMemory[IO]().use { kit =>
      for
        meter  <- kit.meterProvider.get("test")
        alg     = Otel4sCounterAlgebra[IO](meter)
        c      <- alg.unsafeCounter(ResponseSize)
        _      <- alg.add(c, Kibibytes(2))
        points <- kit.collectMetrics
      yield
        val m = points.find(_.getName == "http.response.size").get
        assertEquals(m.getUnit, "By")
        assertEquals(m.getLongSumData.getPoints.asScala.head.getValue, 2048L)
    }

  test("time is recorded in seconds whatever unit it was given in"):
    MetricsTestkit.inMemory[IO]().use { kit =>
      for
        meter  <- kit.meterProvider.get("test")
        alg     = Otel4sCounterAlgebra[IO](meter)
        c      <- alg.unsafeCounter(BusyTime)
        _      <- alg.add(c, Milliseconds(1500))
        _      <- alg.add(c, Seconds(1))
        points <- kit.collectMetrics
      yield
        val m = points.find(_.getName == "worker.busy").get
        assertEquals(m.getUnit, "s")
        assertEqualsDouble(m.getDoubleSumData.getPoints.asScala.head.getValue, 2.5, 1e-9)
    }

  test("a counter only accepts quantities of its own dimension"):
    assert(compileErrors("(alg: Otel4sCounterAlgebra[IO], c: alg.Counter[ResponseSize.type, Information]) => alg.add(c, Seconds(1))").nonEmpty)

  test("histogram boundaries and observations are given in any time unit, recorded in seconds"):
    MetricsTestkit.inMemory[IO]().use { kit =>
      for
        meter  <- kit.meterProvider.get("test")
        alg     = Otel4sHistogramAlgebra[IO](meter)
        h      <- alg.unsafeHistogram(Latency)
        _      <- alg.record(h, Milliseconds(100))
        _      <- alg.record(h, Seconds(2))
        points <- kit.collectMetrics
      yield
        val m  = points.find(_.getName == "http.duration").get
        assertEquals(m.getUnit, "s")
        val pt = m.getHistogramData.getPoints.asScala.head
        assertEquals(pt.getBoundaries.asScala.map(_.doubleValue).toList, List(0.05, 0.25, 1.0))
        assertEquals(pt.getCounts.asScala.map(_.longValue).toList, List(0L, 1L, 0L, 1L))
        assertEqualsDouble(pt.getSum, 2.1, 1e-9)
    }

  test("long kinds round halves away from zero, so opposite amounts cancel"):
    val toLong = SquantsKinds.long(Bytes, "By").toDouble
    assertEquals(toLong(Bytes(2.5)), 3.0)
    assertEquals(toLong(Bytes(-2.5)), -3.0)
    assertEquals(toLong(Bytes(-2.4)), -2.0)
