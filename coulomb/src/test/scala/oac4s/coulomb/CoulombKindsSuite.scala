package oac4s.coulomb

import _root_.coulomb.*
import _root_.coulomb.syntax.*
import _root_.coulomb.units.info.Byte
import _root_.coulomb.units.si.prefixes.{Kilo, Milli}
import _root_.coulomb.units.si.Second
import cats.effect.IO
import munit.CatsEffectSuite
import oac4s.CounterDef
import oac4s.otel4s.Otel4sCounterAlgebra
import org.typelevel.otel4s.oteljava.testkit.metrics.MetricsTestkit
import scala.jdk.CollectionConverters.*
import spire.std.any.given

object ResponseSize extends CounterDef[Quantity[Long, Byte]]("http.response.size", CoulombKinds.bytes)
object BusyTime     extends CounterDef[Quantity[Double, Milli * Second]]("worker.busy", CoulombKinds.milliseconds)

class CoulombKindsSuite extends CatsEffectSuite:
  test("bytes are recorded by value with unit By"):
    MetricsTestkit.inMemory[IO]().use { kit =>
      for
        meter  <- kit.meterProvider.get("test")
        alg     = Otel4sCounterAlgebra[IO](meter)
        c      <- alg.counter(ResponseSize)
        _      <- alg.add(c, 2048L.withUnit[Byte])
        _      <- alg.add(c, 2.0.withUnit[Kilo * Byte].toUnit[Byte].toValue[Long])
        points <- kit.collectMetrics
      yield
        val m = points.find(_.getName == "http.response.size").get
        assertEquals(m.getUnit, "By")
        assertEquals(m.getLongSumData.getPoints.asScala.head.getValue, 4048L)
    }

  test("durations are recorded in the kind's unit"):
    MetricsTestkit.inMemory[IO]().use { kit =>
      for
        meter  <- kit.meterProvider.get("test")
        alg     = Otel4sCounterAlgebra[IO](meter)
        c      <- alg.counter(BusyTime)
        _      <- alg.add(c, 1.5.withUnit[Second].toUnit[Milli * Second])
        points <- kit.collectMetrics
      yield
        val m = points.find(_.getName == "worker.busy").get
        assertEquals(m.getUnit, "ms")
        assertEqualsDouble(m.getDoubleSumData.getPoints.asScala.head.getValue, 1500.0, 1e-9)
    }

  test("a counter rejects quantities in another unit until converted"):
    assert(compileErrors(
      "(alg: Otel4sCounterAlgebra[IO], c: alg.Counter[ResponseSize.type, Quantity[Long, Byte]]) => alg.add(c, 2L.withUnit[Kilo * Byte])"
    ).nonEmpty)
    assert(compileErrors(
      "(alg: Otel4sCounterAlgebra[IO], c: alg.Counter[ResponseSize.type, Quantity[Long, Byte]]) => alg.add(c, 2.0.withUnit[Byte])"
    ).nonEmpty)
    assertNoDiff(compileErrors(
      "(alg: Otel4sCounterAlgebra[IO], c: alg.Counter[ResponseSize.type, Quantity[Long, Byte]]) => alg.add(c, 2.0.withUnit[Kilo * Byte].toUnit[Byte].toValue[Long])"
    ), "")
