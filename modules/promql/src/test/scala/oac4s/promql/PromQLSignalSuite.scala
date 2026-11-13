package oac4s.promql

import oac4s.{HistogramDef, ValueKind}
import oac4s.filter.*
import oac4s.signal.Signal
import scala.concurrent.duration.*

object Dur extends HistogramDef[Double]("rpc.duration", ValueKind.DoubleKind.withUnit("s"), List(0.1, 0.5)):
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
      PromQLSignal.signal(Signal.count(Weird)(Weird.odd === Odd.Plain), shape),
      s"""sum by (outcome) (rate($c{odd="c",env=~"$$env"}[$$__rate_interval]))"""
    )

  test("grouped ratio: missing subset groups are zero"):
    val num = s"""sum by (outcome) (rate($c{outcome="failed",env=~"$$env"}[$$__rate_interval]))"""
    val den = s"""sum by (outcome) (rate($c{env=~"$$env"}[$$__rate_interval]))"""
    assertEquals(
      PromQLSignal.signal(Signal.ratio(Weird)(Filter.All(), Weird.outcome === Outcome.Failed), shape),
      s"(($num or $den * 0) / $den)"
    )

  test("histogram signals keep `le` and the scope; the bucket bound follows the scope"):
    val sel = """{env=~"$env"}"""
    assertEquals(
      PromQLSignal.signal(Signal.quantile(Dur)(0.99, Filter.All()), shape),
      s"histogram_quantile(0.99, sum by (le, outcome) (rate(${d}_bucket$sel[$$__rate_interval])))"
    )
    assertEquals(
      PromQLSignal.signal(Signal.fractionAbove(Dur)(0.5, Filter.All()), shape),
      s"""(1 - (sum by (outcome) (rate(${d}_bucket{env=~"$$env",le="0.5"}[$$__rate_interval])) / """ +
        s"sum by (outcome) (rate(${d}_count$sel[$$__rate_interval]))))"
    )
    assertEquals(
      PromQLSignal.signal(Signal.mean(Dur)(Filter.All()), Shape(Range.Fixed(1.minute))),
      s"(sum(increase(${d}_sum[1m])) / sum(increase(${d}_count[1m])))"
    )
