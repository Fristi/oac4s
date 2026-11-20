package oac4s.alerts.testkit

import cats.effect.IO
import munit.CatsEffectSuite
import oac4s.{GaugeDef, UpDownCounterDef, ValueKind}
import oac4s.alerts.*
import oac4s.filter.*
import scala.concurrent.duration.*

object Depth extends GaugeDef[Double]("queue.depth", ValueKind.DoubleKind):
  val result = label[Result]("result")

object InFlight extends UpDownCounterDef[Long]("jobs.in_flight", ValueKind.LongKind):
  val result = label[Result]("result")

class LevelAlertsSuite extends CatsEffectSuite:
  private val window = 10.minutes

  private val deep = Alert.Level.unsafeFrom(
    id = "deep",
    description = "queue too deep",
    signal = Signal.last(Depth)(Filter.All()),
    window = window,
    critical = 50.0
  )

  private val negative = Alert.Level.unsafeFrom(
    id = "negative",
    description = "in-flight below zero",
    signal = Signal.last(InFlight)(Filter.All()),
    window = window,
    critical = 0L,
    comparator = Comparator.Below
  )

  private def setup(alerts: List[Alert]) = for
    rt <- TestAlertRuntime.manual[IO](alerts)
    ga  = TestGaugeAlgebra[IO](rt.recorder)
    ua  = TestUpDownCounterAlgebra[IO](rt.recorder)
    g  <- ga.unsafeGauge(Depth)
    u  <- ua.unsafeUpDownCounter(InFlight)
  yield (rt, ga, g, ua, u)

  test("a gauge keeps its value without further records; it resolves as soon as it drops"):
    for
      (rt, ga, g, _, _) <- setup(List(deep))
      _      <- ga.record(g, 80.0, Depth.result := Result.Ok)
      seen   <- rt.firing
      _      <- rt.advance(1.minute)
      fired  <- rt.firing
      _      <- rt.advance(30.minutes)
      still  <- rt.firing
      _      <- ga.record(g, 10.0, Depth.result := Result.Ok)
      _      <- rt.advance(1.minute)
      after  <- rt.firing
    yield
      assertEquals(seen, Set.empty, "a sample recorded at now is first seen by the next tick")
      assertEquals(fired, Set(("deep", Severity.Critical)))
      assertEquals(still, fired)
      assertEquals(after, Set.empty)

  test("last sums the series; avg is time-weighted; max and min include the value carried into the window"):
    for
      (rt, ga, g, _, _) <- setup(Nil)
      _    <- ga.record(g, 10.0, Depth.result := Result.Ok)
      _    <- ga.record(g, 5.0, Depth.result := Result.Failed)
      _    <- rt.advance(20.minutes)
      _    <- ga.record(g, 40.0, Depth.result := Result.Ok)
      _    <- rt.advance(5.minutes)
      last <- rt.value(Signal.last(Depth)(Filter.All()), window)
      avg  <- rt.value(Signal.avgOverTime(Depth)(Depth.result === Result.Ok), window)
      max  <- rt.value(Signal.maxOverTime(Depth)(Filter.All()), window)
      min  <- rt.value(Signal.minOverTime(Depth)(Depth.result === Result.Ok), window)
      none <- rt.value(Signal.last(Depth)(Depth.result === Result.Failed), 1.minute).map(_.isDefined)
      byR  <- rt.values(Signal.last(Depth)(Filter.All()), window, List("result"))
    yield
      assertEquals(last, Some(45.0))
      assertEqualsDouble(avg.get, 25.0, 1e-9)
      assertEquals(max, Some(40.0))
      assertEquals(min, Some(10.0))
      assert(none, "a level series never goes stale")
      assertEquals(byR, Map(Map("result" -> "ok") -> 40.0, Map("result" -> "failed") -> 5.0))

  test("an up-down counter is the running sum of its deltas, negatives included"):
    for
      (rt, _, _, ua, u) <- setup(List(negative))
      _     <- ua.add(u, 5L)
      _     <- ua.dec(u)
      _     <- ua.add(u, -7)
      _     <- ua.inc(u)
      v     <- rt.value(Signal.last(InFlight)(Filter.All()), window)
      _     <- rt.advance(1.minute)
      fires <- rt.firing
    yield
      assertEquals(v, Some(-2.0))
      assertEquals(fires, Set(("negative", Severity.Critical)))

  test("a level without series has no data"):
    val missing = Alert.Level.unsafeFrom(
      id = "missing",
      description = "no depth",
      signal = Signal.last(Depth)(Filter.All()),
      window = window,
      critical = 1.0,
      onMissingData = OnMissingData.NotifyNoData
    )
    for
      (rt, ga, g, _, _) <- setup(List(missing))
      _      <- rt.advance(1.minute)
      before <- rt.active
      _      <- ga.record(g, 0.0)
      _      <- rt.advance(1.minute)
      after  <- rt.active
    yield
      assertEquals(before.values.toList.map(_.getClass.getSimpleName), List("NoData"))
      assertEquals(after, Map.empty)

  test("non-finite values are rejected"):
    for
      (_, ga, g, _, _) <- setup(Nil)
      gaugeNaN <- ga.record(g, Double.NaN).attempt
    yield assert(gaugeNaN.isLeft)

  test("Expr rejects a bare level signal"):
    val e = Alert.Expr.from("e", "e", Signal.last(Depth)(Filter.All()), window, critical = 1)
    assert(e.left.exists(_.contains("Alert.Level")))
