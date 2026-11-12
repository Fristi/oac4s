package oac4s.coulomb

import _root_.coulomb.*
import _root_.coulomb.syntax.*
import _root_.coulomb.units.info.Byte
import _root_.coulomb.units.info.prefixes.Kibi
import _root_.coulomb.units.si.prefixes.{Kilo, Milli}
import _root_.coulomb.units.si.Second
import cats.effect.IO
import munit.CatsEffectSuite
import oac4s.CounterDef
import oac4s.otel4s.Otel4sCounterAlgebra
import org.typelevel.otel4s.oteljava.testkit.metrics.MetricsTestkit
import scala.jdk.CollectionConverters.*

object ResponseSize extends CounterDef[Quantity[Long, Byte]]("http.response.size", CoulombKinds.long[Byte]("By"))
object BusyTime     extends CounterDef[Quantity[Double, Milli * Second]]("worker.busy", CoulombKinds.double[Milli * Second]("ms"))

class CoulombKindsSuite extends CatsEffectSuite:
  test("bytes in any information unit are converted to the counter's unit"):
    MetricsTestkit.inMemory[IO]().use { kit =>
      for
        meter  <- kit.meterProvider.get("test")
        alg     = Otel4sCounterAlgebra[IO](meter)
        c      <- alg.counter(ResponseSize)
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
        c      <- alg.counter(BusyTime)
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
