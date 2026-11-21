package oac4s.promql

import oac4s.{Buckets, HistogramDef, ValueKind}
import oac4s.filter.*
import oac4s.signal.Signal
import scala.concurrent.duration.*

object Dur extends HistogramDef[Double]("rpc.duration", Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("s"))(0.1, 0.5)):
  val outcome = label[Outcome]("outcome")

class PromQLSignalSuite extends munit.FunSuite:
  private val c     = "weird_total"
  private val d     = "rpc_duration_seconds"
  private val shape = Shape(Range.Raw("$__rate_interval"), by = List("outcome"), scope = List("env=~\"$env\""), perSecond = true)

  test("fixed window, ungrouped: the alert form"):
    assertEquals(
      PromQLSignal.signal(Signal.count(Weird)(Weird.outcome === Outcome.Ok), 5.minutes),
      s"""(sum(increase($c{outcome="ok"}[5m])) or vector(0))"""
    )

  test("grouped rate with scope matchers; no label-less zero series"):
    assertEquals(
      PromQLSignal.unsafeSignal(Signal.count(Weird)(Weird.odd === Odd.Plain), shape),
      s"""sum by (outcome) (rate($c{odd="c",env=~"$$env"}[$$__rate_interval]))"""
    )

  test("grouped ratio: missing subset groups are zero"):
    val num = s"""sum by (outcome) (rate($c{outcome="failed",env=~"$$env"}[$$__rate_interval]))"""
    val den = s"""sum by (outcome) (rate($c{env=~"$$env"}[$$__rate_interval]))"""
    assertEquals(
      PromQLSignal.unsafeSignal(Signal.ratio(Weird)(Filter.All(), Weird.outcome === Outcome.Failed), shape),
      s"(($num or $den * 0) / $den)"
    )

  test("histogram signals keep `le` and the scope; the bucket bound follows the scope"):
    val sel = """{env=~"$env"}"""
    assertEquals(
      PromQLSignal.unsafeSignal(Signal.quantile(Dur)(0.99, Filter.All()), shape),
      s"histogram_quantile(0.99, sum by (le, outcome) (rate(${d}_bucket$sel[$$__rate_interval])))"
    )
    assertEquals(
      PromQLSignal.unsafeSignal(Signal.fractionAbove(Dur)(0.5, Filter.All()), shape),
      s"""(1 - (sum by (outcome) (rate(${d}_bucket{env=~"$$env",le="0.5"}[$$__rate_interval])) / """ +
        s"sum by (outcome) (rate(${d}_count$sel[$$__rate_interval]))))"
    )
    assertEquals(
      PromQLSignal.unsafeSignal(Signal.mean(Dur)(Filter.All()), Shape(Range.Fixed(1.minute))),
      s"(sum(increase(${d}_sum[1m])) / sum(increase(${d}_count[1m])))"
    )

  private val fixed   = Shape(Range.Fixed(1.minute), by = List("outcome"))
  private val okC     = Signal.count(Weird)(Weird.outcome === Outcome.Ok)
  private val allC    = Signal.count(Weird)(Filter.All())
  private val okInc   = s"""sum by (outcome) (increase($c{outcome="ok"}[1m]))"""
  private val allInc  = s"""sum by (outcome) (increase($c[1m]))"""

  test("composites: leaves are matched on the groups, constants are scalars, counts aren't zero-filled"):
    assertEquals(PromQLSignal.unsafeSignal(okC / allC, fixed), s"($okInc / on(outcome) $allInc)")
    assertEquals(PromQLSignal.unsafeSignal(okC * 100, fixed), s"($okInc * 100)")
    assertEquals(
      PromQLSignal.unsafeSignal(okC - allC, Shape(Range.Fixed(1.minute))),
      s"""(sum(increase($c{outcome="ok"}[1m])) - on() sum(increase($c[1m])))"""
    )

  test("composites: scalar functions"):
    assertEquals(PromQLSignal.unsafeSignal((okC - allC).abs, fixed), s"abs(($okInc - on(outcome) $allInc))")
    assertEquals(PromQLSignal.unsafeSignal(okC.clampMin(1).clampMax(2.5), fixed), s"clamp_max(clamp_min($okInc, 1), 2.5)")
    assertEquals(PromQLSignal.unsafeSignal(okC.log10, fixed), s"log10($okInc)")
    assertEquals(PromQLSignal.unsafeSignal(okC.log2, fixed), s"log2($okInc)")

  test("orZero: vector(0) ungrouped, the expected groups when grouped"):
    assertEquals(
      PromQLSignal.unsafeSignal(okC.orZero + 1, Shape(Range.Fixed(1.minute))),
      s"""((sum(increase($c{outcome="ok"}[1m])) or vector(0)) + 1)"""
    )
    val groups = List(Map("outcome" -> "ok"), Map("outcome" -> "failed"))
    assertEquals(
      PromQLSignal.unsafeSignal(okC.orZero / allC, fixed.copy(expected = Some(groups))),
      s"""(($okInc or ((label_replace(vector(1), "outcome", "ok", "", "") or label_replace(vector(1), "outcome", "failed", "", "")) * 0)) / on(outcome) $allInc)"""
    )
    assert(PromQLSignal.signal(okC.orZero, fixed).left.exists(_.contains("needs the expected groups")))
    intercept[IllegalArgumentException](PromQLSignal.unsafeSignal(okC.orZero, fixed))

  test("per unit uses rate; shifts add an offset to every selector"):
    assertEquals(PromQLSignal.unsafeSignal(Signal.perSecond(okC), fixed), s"""sum by (outcome) (rate($c{outcome="ok"}[1m]))""")
    assertEquals(PromQLSignal.unsafeSignal(Signal.perMinute(okC), fixed), s"""(sum by (outcome) (rate($c{outcome="ok"}[1m])) * 60)""")
    assertEquals(
      PromQLSignal.unsafeSignal(okC - okC.shifted(7.days), fixed),
      s"""($okInc - on(outcome) sum by (outcome) (increase($c{outcome="ok"}[1m] offset 7d)))"""
    )
    assertEquals(
      PromQLSignal.unsafeSignal(okC.shifted(1.hour).shifted(1.day), fixed),
      s"""sum by (outcome) (increase($c{outcome="ok"}[1m] offset 25h))"""
    )

  test("histogram sum"):
    assertEquals(PromQLSignal.unsafeSignal(Signal.sum(Dur)(Filter.All()), Shape(Range.Fixed(1.minute))), s"sum(increase(${d}_sum[1m]))")

  test("present: every leaf outside orZero needs base events, in its own shifted window"):
    assertEquals(PromQLSignal.present(okC, fixed, "> 0"), s"$okInc > 0")
    assertEquals(
      PromQLSignal.present(okC / okC.shifted(1.day), fixed, "> 0"),
      s"""($okInc > 0) and on(outcome) (sum by (outcome) (increase($c{outcome="ok"}[1m] offset 1d)) > 0)"""
    )
    assertEquals(PromQLSignal.present(okC.orZero / allC, fixed, "> 0"), s"$allInc > 0")

  test("level leaves: statistic per series, then combined across series"):
    object Depth extends oac4s.GaugeDef[Long]("queue.depth", ValueKind.LongKind):
      val outcome = label[Outcome]("outcome")
    val sel = """queue_depth{outcome="ok",env=~"$env"}[$__rate_interval]"""
    val ok  = Depth.outcome === Outcome.Ok
    assertEquals(PromQLSignal.unsafeSignal(Signal.last(Depth)(ok), shape), s"sum by (outcome) (last_over_time($sel))")
    assertEquals(PromQLSignal.unsafeSignal(Signal.avgOverTime(Depth)(ok), shape), s"sum by (outcome) (avg_over_time($sel))")
    assertEquals(PromQLSignal.unsafeSignal(Signal.maxOverTime(Depth)(ok), shape), s"max by (outcome) (max_over_time($sel))")
    assertEquals(PromQLSignal.unsafeSignal(Signal.minOverTime(Depth)(ok), shape), s"min by (outcome) (min_over_time($sel))")
    assertEquals(
      PromQLSignal.signal(Signal.last(Depth)(Filter.All()).shifted(1.hour), 5.minutes),
      "sum(last_over_time(queue_depth[5m] offset 1h))"
    )

  test("present: a level base has data where a series has a value, whatever the event cutoff"):
    object Depth extends oac4s.GaugeDef[Long]("queue.depth", ValueKind.LongKind):
      val outcome = label[Outcome]("outcome")
    val s = Signal.last(Depth)(Filter.All()) / Signal.count(Weird)(Filter.All())
    assertEquals(
      PromQLSignal.present(s, fixed, ">= 5"),
      s"(count by (outcome) (last_over_time(queue_depth[1m])) > 0) and on(outcome) ($allInc >= 5)"
    )
