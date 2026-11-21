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
    assertEquals(ok.map(_.expectedGroups.map(_.size)), Right(Some(4)))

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

  test("open groupBy labels: no expected groups, no MaxGroups limit, no no-data modes or orZero"):
    object Pools extends oac4s.CounterDef[Long]("pools", oac4s.ValueKind.LongKind):
      val pool = label[String]("pool")
    val count = Signal.count(Pools)(Filter.All())
    val ok    = Alert.Count.from("ok", "", count, 1.minute, critical = 1, groupBy = List(Pools.pool))
    assertEquals(ok.map(_.expectedGroups), Right(None))
    for mode <- List(OnMissingData.NotifyNoData, OnMissingData.ShowNoData) do
      val e = Alert.Count.from("nd", "", count, 1.minute, critical = 1, groupBy = List(Pools.pool), onMissingData = mode)
      assert(e.left.exists(_.contains("needs closed groupBy labels, 'pool' is open")), e)
    val zero = Alert.Expr.from("z", "", count.orZero / count, 1.minute, critical = 1, groupBy = List(Pools.pool))
    assert(zero.left.exists(_.contains("orZero needs closed groupBy labels")), zero)
