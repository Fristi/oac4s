package oac4s.alerts.testkit

import cats.effect.IO
import cats.syntax.all.*
import munit.CatsEffectSuite
import oac4s.{Buckets, HistogramDef, ValueKind}
import oac4s.alerts.*
import oac4s.filter.*
import scala.concurrent.duration.*

final case class Millis(n: Long)

/** Recorded in seconds, given in milliseconds. */
object Duration
    extends HistogramDef[Millis](
      "job.duration",
      Buckets.unsafeFrom(ValueKind.DoubleKind.contramap[Millis](_.n / 1000.0).withUnit("s"))(Millis(100), Millis(300), Millis(1000))
    ):
  val result = label[Result]("result")

object HistogramAlerts:
  val p90 = Alert.Measure.unsafeFrom(
    id = "job-p90",
    description = "p90 job duration",
    signal = Signal.quantile(Duration)(0.9, Filter.All()),
    window = 10.minutes,
    warning = Some(Millis(200)),
    critical = Millis(700)
  )

  val slow = Alert.Ratio.unsafeFrom(
    id = "slow-jobs",
    description = "jobs slower than 300ms",
    signal = Signal.fractionAbove(Duration)(Millis(300), Filter.All()),
    window = 10.minutes,
    critical = Percent(10),
    minEvents = Some(10)
  )

  val mean = Alert.Measure.unsafeFrom(
    id = "job-mean",
    description = "mean duration of failed jobs",
    signal = Signal.mean(Duration)(Duration.result === Result.Failed),
    window = 10.minutes,
    critical = Millis(500)
  )

  val idle = Alert.Count.unsafeFrom(
    id = "no-jobs",
    description = "no jobs ran",
    signal = Signal.count(Duration)(Filter.All()),
    window = 5.minutes,
    critical = 1,
    comparator = Comparator.Below
  )

  val all = List(p90, slow, mean, idle)

class HistogramAlertsSuite extends CatsEffectSuite:
  import HistogramAlerts.*

  private val ok     = List(Duration.result := Result.Ok)
  private val failed = List(Duration.result := Result.Failed)

  private def setup =
    for
      rt <- TestAlertRuntime.manual[IO](all)
      alg = TestHistogramAlgebra[IO](rt.recorder)
      h  <- alg.unsafeHistogram(Duration)
    yield (rt, alg, h)

  test("histogram_quantile interpolates within buckets like Prometheus"):
    val bs = Vector(0.1 -> 5.0, 0.3 -> 8.0, 1.0 -> 10.0, Double.PositiveInfinity -> 10.0)
    assertEqualsDouble(Evaluator.histogramQuantile(0.5, bs).get, 0.1, 1e-9)
    assertEqualsDouble(Evaluator.histogramQuantile(0.2, bs).get, 0.04, 1e-9)                 // first bucket from 0
    assertEqualsDouble(Evaluator.histogramQuantile(0.65, bs).get, 0.2, 1e-9)                 // halfway 0.1..0.3
    assertEqualsDouble(Evaluator.histogramQuantile(0.9, bs).get, 0.65, 1e-9)                 // halfway 0.3..1
    val inInf = Vector(0.1 -> 1.0, 1.0 -> 1.0, Double.PositiveInfinity -> 4.0)
    assertEquals(Evaluator.histogramQuantile(0.9, inInf), Some(1.0))                         // highest finite bound
    assertEquals(Evaluator.histogramQuantile(0.9, Vector(1.0 -> 0.0, Double.PositiveInfinity -> 0.0)), None)

  test("observations are recorded as Prometheus classic histogram series"):
    for
      (rt, alg, h) <- setup
      _            <- alg.record(h, Millis(250), ok*)
      _            <- alg.record(h, Millis(2000), ok*)
      _            <- rt.advance(1.minute)
      p90          <- rt.value(p90)
      m            <- rt.value(mean)
      n            <- rt.value(idle)
    yield
      assertEquals(p90, Some(1.0))  // rank 1.8 lands in +Inf: highest finite bound
      assertEquals(m, None)         // no failed observations
      assertEquals(n, Some(2.0))

  test("quantile, fraction above, mean and count alerts fire on their signals"):
    for
      (rt, alg, h) <- setup
      _            <- (1 to 8).toList.traverse_(_ => alg.record(h, Millis(50), ok*))
      _            <- (1 to 2).toList.traverse_(_ => alg.record(h, Millis(800), failed*))
      _            <- rt.advance(1.minute)
      firing1      <- rt.firing
      p90v         <- rt.value(p90)
      slowv        <- rt.value(slow)
      _            <- (1 to 10).toList.traverse_(_ => alg.record(h, Millis(900), failed*))
      _            <- rt.advance(1.minute)
      firing2      <- rt.firing
    yield
      // 10 observations: 8 in (0, 0.1], 2 in (0.3, 1]; rank 9 is halfway through (0.3, 1]
      assertEqualsDouble(p90v.get, 0.65, 1e-9)
      assertEqualsDouble(slowv.get, 0.2, 1e-9)
      assertEquals(firing1, Set("job-p90" -> Severity.Warning, "job-mean" -> Severity.Critical, "slow-jobs" -> Severity.Critical))
      assert(firing2.contains("job-p90" -> Severity.Critical), firing2)
      // idle: 5m window still has 20 jobs
      assert(!firing2.exists(_._1 == "no-jobs"), firing2)

  test("measures without observations, or below minEvents, do not fire"):
    for
      (rt, alg, h) <- setup
      _            <- rt.advance(1.minute)
      empty        <- rt.firing
      _            <- (1 to 5).toList.traverse_(_ => alg.record(h, Millis(900), ok*))
      _            <- rt.advance(1.minute)
      few          <- rt.firing
    yield
      assertEquals(empty, Set("no-jobs" -> Severity.Critical))
      assert(few.contains("job-p90" -> Severity.Critical), few)
      assert(!few.exists(_._1 == "slow-jobs"), few) // 5 < minEvents

  test("validation: quantile range, bound must be a bucket boundary"):
    val q = Alert.Measure.from("q", "", Signal.quantile(Duration)(1.5, Filter.All()), 1.minute, critical = Millis(1))
    assert(q.left.exists(_.contains("quantile must be in (0, 1)")), q)
    val b = Alert.Ratio.from("b", "", Signal.fractionAbove(Duration)(Millis(200), Filter.All()), 1.minute, critical = Percent(1))
    assert(b.left.exists(_.contains("not a bucket boundary")), b)
