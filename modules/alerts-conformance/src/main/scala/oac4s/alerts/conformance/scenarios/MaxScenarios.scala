package oac4s.alerts.conformance.scenarios

import oac4s.{Buckets, HistogramDef, ValueKind}
import oac4s.alerts.*
import oac4s.alerts.conformance.{Feature, Instance, Scenario, Tolerance}
import oac4s.alerts.conformance.Step.*
import oac4s.filter.*
import scala.concurrent.duration.*

/** Alerts on the largest observation, with bucket bounds as thresholds. */
object MaxScenarios:
  object Threshold:
    final val Id = "max_threshold"

    object Latency
        extends HistogramDef[Double](Scenario.metricPrefix(Id) + "latency", Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("s"))(0.1, 0.3, 1.0, 5.0)):
      val handler = label[Handler]("handler")

    private val W = 1.minute

    val max = Alert.Measure.unsafeFrom(
      id = s"$Id-max",
      description = "slowest call",
      signal = Signal.max(Latency)(Filter.All()),
      window = W,
      warning = Some(0.3),
      critical = 1.0
    )

    val perHandler = Alert.Measure.unsafeFrom(
      id = s"$Id-per-handler",
      description = "slowest call per handler",
      signal = Signal.max(Latency)(Filter.All()),
      window = W,
      critical = 1.0,
      groupBy = List(Latency.handler)
    )

    /** Above the highest finite bound: only the `+Inf` bucket can tell. */
    val top = Alert.Measure.unsafeFrom(
      id = s"$Id-top",
      description = "call slower than the last bucket",
      signal = Signal.max(Latency)(Filter.All()),
      window = W,
      critical = 5.0
    )

    private val inv = Latency.handler := Handler.Invoice
    private val ref = Latency.handler := Handler.Refund
    private val Inv = "handler" -> "Invoice"
    private val Ref = "handler" -> "Refund"
    private val Exact = Tolerance.Absolute(1e-9)

    val scenario = Scenario(Id, "max above a bucket bound fires per group", List(max, perHandler, top), Set(Feature.Max, Feature.GroupBy))(
      emit(e => e.record(Latency)(List(0.05), inv) *> e.record(Latency)(List(0.05), ref)),
      hold(20.seconds)(),
      emit(_.record(Latency)(List(0.5), inv)), // t=20
      expectWithin(10.seconds)(Instance.warning(max)),
      expectValue(Signal.max(Latency)(Filter.All()), W, Some(1.0), Exact), // upper bound of (0.3, 1]
      emit(_.record(Latency)(List(2.0), ref)), // t=30
      expectWithin(10.seconds)(Instance.warning(max), Instance.critical(max), Instance.critical(perHandler, Ref)),
      expectValues(Signal.max(Latency)(Filter.All()), W, Exact, Latency.handler)(Map(Inv) -> 1.0, Map(Ref) -> 5.0),
      emit(_.record(Latency)(List(7.0), inv)), // t=40, in the +Inf bucket
      expectWithin(10.seconds)(
        Instance.warning(max),
        Instance.critical(max),
        Instance.critical(perHandler, Inv),
        Instance.critical(perHandler, Ref),
        Instance.critical(top)
      ),
      // The value can't go past the highest finite bound, but the alert above it fired.
      expectValue(Signal.max(Latency)(Filter.All()), W, Some(5.0), Exact),
      expectWithin(70.seconds)() // everything has left the window by t=100
    )

  val all: List[Scenario] = List(Threshold.scenario)
