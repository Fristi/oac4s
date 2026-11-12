package oac4s.squants

import _root_.squants.information.{Bytes, Information, Kibibytes}
import _root_.squants.time.{Milliseconds, Seconds, Time}
import cats.effect.IO
import munit.CatsEffectSuite
import oac4s.CounterDef
import oac4s.otel4s.Otel4sCounterAlgebra
import org.typelevel.otel4s.oteljava.testkit.metrics.MetricsTestkit
import scala.jdk.CollectionConverters.*

object ResponseSize extends CounterDef[Information]("http.response.size", SquantsKinds.long(Bytes, "By"))
object BusyTime     extends CounterDef[Time]("worker.busy", SquantsKinds.double(Seconds, "s"))

class SquantsKindsSuite extends CatsEffectSuite:
  test("information is recorded as whole bytes with unit By"):
    MetricsTestkit.inMemory[IO]().use { kit =>
      for
        meter  <- kit.meterProvider.get("test")
        alg     = Otel4sCounterAlgebra[IO](meter)
        c      <- alg.counter(ResponseSize)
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
        c      <- alg.counter(BusyTime)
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
