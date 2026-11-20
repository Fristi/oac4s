package oac4s.alerts.conformance.scenarios

import oac4s.{Buckets, HistogramDef, ValueKind}
import oac4s.alerts.*
import oac4s.alerts.conformance.{Feature, Instance, Scenario}
import oac4s.alerts.conformance.Step.*
import oac4s.filter.*
import scala.concurrent.duration.*

object HistogramScenarios:
  /** Quantile, fraction above, mean and count alerts on one histogram. */
  object Alerts:
    final val Id = "histogram_alerts"

    object Latency
        extends HistogramDef[Double](Scenario.metricPrefix(Id) + "latency", Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("s"))(0.1, 0.3, 1.0)):
      val result = label[Result]("result")

    val p90 = Alert.Measure.unsafeFrom(
      id = s"$Id-p90",
      description = "p90 latency",
      signal = Signal.quantile(Latency)(0.9, Filter.All()),
      window = 1.minute,
      warning = Some(0.2),
      critical = 0.7
    )

    val slow = Alert.Ratio.unsafeFrom(
      id = s"$Id-slow",
      description = "slower than 300ms",
      signal = Signal.fractionAbove(Latency)(0.3, Filter.All()),
      window = 1.minute,
      critical = Percent(10),
      minEvents = Some(10)
    )

    val mean = Alert.Measure.unsafeFrom(
      id = s"$Id-mean",
      description = "mean latency of failures",
      signal = Signal.mean(Latency)(Latency.result === Result.Failed),
      window = 1.minute,
      critical = 0.5
    )

    val idle = Alert.Count.unsafeFrom(
      id = s"$Id-idle",
      description = "no observations",
      signal = Signal.count(Latency)(Filter.All()),
      window = 1.minute,
      critical = 1,
      comparator = Comparator.Below
    )

    private val ok     = List(Latency.result := Result.Ok)
    private val failed = List(Latency.result := Result.Failed)

    val scenario = Scenario(
      Id,
      "quantile, fraction above, mean and count alerts fire on their signals",
      List(p90, slow, mean, idle),
      Set(Feature.Quantile(0.9), Feature.FractionAbove, Feature.Mean, Feature.MinEvents, Feature.Count, Feature.ComparatorBelow)
    )(
      // Baseline observations. Prometheus never counts them (the first sample of a new series has nothing for
      // `increase()` to diff against) while the testkit does, so nothing is asserted until they leave the window.
      emit(e => e.record(Latency)(List(0.05), ok*) *> e.record(Latency)(List(0.05), failed*)),
      Advance(60.seconds),
      expect(Instance.critical(idle)),
      // t=60: 8 x 50ms, 2 x 800ms -> p90 0.65s, 20% slower than 300ms, failures average 800ms
      emit(e => e.record(Latency)(List.fill(8)(0.05), ok*) *> e.record(Latency)(List.fill(2)(0.8), failed*)),
      expectWithin(10.seconds)(Instance.warning(p90), Instance.critical(slow), Instance.critical(mean)),
      // t=70: 10 more failures at 900ms -> p90 ~0.88s
      emit(_.record(Latency)(List.fill(10)(0.9), failed*)),
      expectWithin(10.seconds)(Instance.warning(p90), Instance.critical(p90), Instance.critical(slow), Instance.critical(mean)),
      // Measures have no value without observations, so only the idle count fires once all have left.
      expectWithin(60.seconds)(Instance.critical(idle))
    )

  val all: List[Scenario] = List(Alerts.scenario)
