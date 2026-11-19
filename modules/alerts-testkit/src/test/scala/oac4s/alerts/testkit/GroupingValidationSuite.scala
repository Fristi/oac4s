package oac4s.alerts.testkit

import oac4s.alerts.*
import oac4s.filter.*
import scala.concurrent.duration.{DurationInt, given}

class GroupingValidationSuite extends munit.FunSuite:
  test("groupBy only accepts labels of the signal's metric, once each"):
    val foreign = Alert.Count.from("f", "", Signal.count(Jobs)(Filter.All()), 1.minute, critical = 1, groupBy = List(OtherJobs.result))
    assert(foreign.left.exists(_.contains("groupBy label 'result' is not a label of jobs")), foreign)
    val twice = Alert.Count.from("t", "", Signal.count(Jobs)(Filter.All()), 1.minute, critical = 1, groupBy = List(Jobs.result, Jobs.result))
    assert(twice.left.exists(_.contains("listed twice")), twice)
    val ok = Alert.Count.from("ok", "", Signal.count(Jobs)(Filter.All()), 1.minute, critical = 1, groupBy = List(Jobs.result, Jobs.failure))
    assertEquals(ok.map(_.expectedGroups.size), Right(4))

  test("max thresholds must be bucket bounds, with Comparator.Above"):
    val max = Signal.max(oac4s.alerts.testkit.Duration)(Filter.All())
    assert(Alert.Measure.from("m", "", max, 1.minute, critical = Millis(300)).isRight)
    val off = Alert.Measure.from("m", "", max, 1.minute, critical = Millis(200), warning = Some(Millis(100)))
    assert(off.left.exists(e => e.contains("max threshold 0.2 is not a bucket boundary") && !e.contains("0.1 is")), off)
    val below = Alert.Measure.from("m", "", max, 1.minute, critical = Millis(300), comparator = Comparator.Below)
    assert(below.left.exists(_.contains("only support Comparator.Above")), below)

  test("max is the upper bound of the highest bucket with observations"):
    val bs = Vector(0.1 -> 2.0, 0.3 -> 2.0, 1.0 -> 3.0, Double.PositiveInfinity -> 3.0)
    assertEquals(Evaluator.histogramQuantile(1.0, bs), Some(1.0))
    assertEquals(Evaluator.histogramQuantile(1.0, Vector(1.0 -> 1.0, Double.PositiveInfinity -> 2.0)), Some(1.0))
