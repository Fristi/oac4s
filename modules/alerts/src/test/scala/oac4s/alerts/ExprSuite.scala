package oac4s.alerts

import oac4s.{Buckets, CounterDef, HistogramDef, LabelKey, ValueKind}
import oac4s.filter.*
import scala.concurrent.duration.*

val ChannelKey = LabelKey[Channel]("channel")

object Visits extends CounterDef[Long]("visits", ValueKind.LongKind):
  val channel = label(ChannelKey)
  val status  = label[Status]("status")

object Carts extends CounterDef[Long]("carts", ValueKind.LongKind):
  val channel = label(ChannelKey)

object Sizes extends HistogramDef[Double]("sizes", Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("By"))(10.0, 100.0)):
  val channel = label(ChannelKey)

class ExprSuite extends munit.FunSuite:
  private val visits     = Signal.count(Visits)(Filter.All())
  private val carts      = Signal.count(Carts)(Filter.All())
  private val conversion = carts / visits

  private def expr(signal: Signal, groupBy: List[Signal.GroupBy] = Nil) =
    Alert.Expr.from("conv", "conversion", signal, 1.hour, critical = 0.1, comparator = Comparator.Below, groupBy = groupBy)

  test("cross-metric expressions group by shared label keys"):
    val a = expr(conversion, List(ChannelKey)).fold(e => fail(e), identity)
    assertEquals(a.groupKeys, List("channel"))
    assertEquals(a.expectedGroups.map(_.size), Some(Channel.values.length))
    assertEquals(a.signal.metrics.map(_.name), List("carts", "visits"))

  test("a metric's own label only groups expressions over that metric"):
    assert(expr(visits - visits.shifted(1.day), List(Visits.status)).isRight)
    val e = expr(conversion, List(Visits.channel))
    assert(e.left.exists(_.contains("group carts, visits by a shared LabelKey")), e)
    val missing = expr(Signal.count(Payments)(Filter.All()) / visits, List(ChannelKey))
    assert(missing.left.exists(_.contains("groupBy label 'channel' is not a label of payments, visits")), missing)

  test("single signals use their dedicated alert case; constants alone are not signals"):
    assert(expr(visits).left.exists(_.contains("use Alert.Count")))
    assert(expr(Signal.const(1) + 2).left.exists(_.contains("needs at least one metric")))
    assert(expr(Signal.sum(Sizes)(Filter.All())).isRight)

  test("composites validate their parts"):
    assert(expr(visits.shifted(0.seconds)).left.exists(_.contains("shift must be positive")))
    assert(expr(visits.shifted(1500.millis)).left.exists(_.contains("whole seconds")))
    assert(expr(visits.clampMax(Double.NaN)).left.exists(_.contains("clamp_max bound must be finite")))
    assert(expr(Signal.per(visits, 0.seconds)).left.exists(_.contains("per unit")))
    assert(expr(Signal.quantile(Sizes)(1.5, Filter.All()) * 2).left.exists(_.contains("quantile must be in (0, 1)")))

  test("bases skip leaves under orZero and carry their shift"):
    val s = carts.orZero / visits.shifted(1.day)
    assertEquals(s.leaves.map(_.metric.name), List("carts", "visits"))
    assertEquals(s.bases.map(b => b.metric.name -> b.shift), List("visits" -> 1.day))

  test("operators: division by zero and non-finite results have no value"):
    assertEquals(Signal.BinOp.Div(1, 0), None)
    assertEquals(Signal.BinOp.Sub(3, 1), Some(2.0))
    assertEquals(Signal.Fn.Log10(0), None)
    assertEquals(Signal.Fn.ClampMin(2)(1), Some(2.0))
