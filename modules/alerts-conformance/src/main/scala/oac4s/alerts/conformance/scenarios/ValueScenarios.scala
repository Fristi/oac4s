package oac4s.alerts.conformance.scenarios

import oac4s.{Buckets, CounterDef, HistogramDef, ValueKind}
import oac4s.alerts.*
import oac4s.alerts.conformance.{Feature, Scenario, Tolerance}
import oac4s.alerts.conformance.Step.*
import oac4s.filter.*
import scala.concurrent.duration.*

/** Signal values, checked directly rather than through thresholds. */
object ValueScenarios:
  private val W = 1.minute

  /** Counts only approximately match on Prometheus, which extrapolates `increase()`. */
  private val ApproxCount = Tolerance.Relative(0.15)
  private val Close       = Tolerance.Absolute(0.01)

  object Counter:
    final val Id = "values_counter"

    object Jobs extends CounterDef[Long](Scenario.metricPrefix(Id) + "jobs", ValueKind.LongKind):
      val result = label[Result]("result")
      val failure = label[Kind]("kind")

    private val ok        = List(Jobs.result := Result.Ok)
    private val fatal     = List(Jobs.result := Result.Failed, Jobs.failure := Kind.Fatal)
    private val transient = List(Jobs.result := Result.Failed, Jobs.failure := Kind.Transient)

    val scenario = Scenario(Id, "count and ratio values", Nil, Set(Feature.Count, Feature.Ratio, Feature.FilterIn))(
      emit(e => e.add(Jobs)(0L, ok*) *> e.add(Jobs)(0L, fatal*) *> e.add(Jobs)(0L, transient*)),
      Advance(70.seconds),
      emit(e => e.add(Jobs)(30L, ok*) *> e.add(Jobs)(6L, fatal*) *> e.add(Jobs)(4L, transient*)),
      Advance(10.seconds),
      expectValue(Signal.count(Jobs)(Filter.All()), W, Some(40), ApproxCount),
      expectValue(Signal.count(Jobs)(Jobs.result === Result.Failed), W, Some(10), ApproxCount),
      expectValue(Signal.count(Jobs)(Jobs.failure.in(Kind.Transient)), W, Some(4), ApproxCount),
      expectValue(Signal.ratio(Jobs)(base = Filter.All(), subset = Jobs.result === Result.Failed), W, Some(0.25), Close),
      expectValue(Signal.ratio(Jobs)(base = Jobs.result === Result.Failed, subset = Jobs.failure === Kind.Transient), W, Some(0.4), Close),
      // No base events: no value.
      expectValue(Signal.ratio(Jobs)(base = Jobs.result === Result.Ok && Jobs.failure === Kind.Fatal, subset = Filter.All()), W, None, Close)
    )

  object Histogram:
    final val Id = "values_histogram"

    object Latency
        extends HistogramDef[Double](Scenario.metricPrefix(Id) + "latency", Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("s"))(0.1, 0.3, 1.0)):
      val result = label[Result]("result")
      val failure = label[Kind]("kind")

    private val ok     = List(Latency.result := Result.Ok)
    private val failed = List(Latency.result := Result.Failed, Latency.failure := Kind.Transient)

    val scenario = Scenario(
      Id,
      "quantile, fraction above, mean and count values",
      Nil,
      Set(Feature.Quantile(0.9), Feature.Quantile(0.5), Feature.FractionAbove, Feature.Mean, Feature.Count)
    )(
      emit(e => e.record(Latency)(List(0.05), ok*) *> e.record(Latency)(List(0.05), failed*)),
      Advance(70.seconds), // the baseline has left the window
      emit(e => e.record(Latency)(List.fill(8)(0.05), ok*) *> e.record(Latency)(List.fill(2)(0.8), failed*)),
      Advance(10.seconds),
      expectValue(Signal.count(Latency)(Filter.All()), W, Some(10), ApproxCount),
      expectValue(Signal.quantile(Latency)(0.9, Filter.All()), W, Some(0.65), Close),   // halfway through (0.3, 1]
      expectValue(Signal.quantile(Latency)(0.5, Filter.All()), W, Some(0.0625), Close), // 5/8 into (0, 0.1]
      expectValue(Signal.fractionAbove(Latency)(0.3, Filter.All()), W, Some(0.2), Close),
      expectValue(Signal.mean(Latency)(Latency.result === Result.Failed), W, Some(0.8), Close),
      expectValue(Signal.mean(Latency)(Latency.result === Result.Ok), W, Some(0.05), Close),
      // No observations: no value.
      expectValue(Signal.mean(Latency)(Latency.failure === Kind.Fatal), W, None, Close),
      expectValue(Signal.quantile(Latency)(0.9, Latency.failure === Kind.Fatal), W, None, Close),
      expectValue(Signal.fractionAbove(Latency)(0.3, Latency.failure === Kind.Fatal), W, None, Close)
    )

  val all: List[Scenario] = List(Counter.scenario, Histogram.scenario)
