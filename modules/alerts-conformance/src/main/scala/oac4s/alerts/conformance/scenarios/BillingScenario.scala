package oac4s.alerts.conformance.scenarios

import cats.syntax.all.*
import oac4s.{Buckets, CounterDef, HistogramDef, LabelCodec, ValueKind}
import oac4s.alerts.*
import oac4s.alerts.conformance.{Feature, Instance, Scenario}
import oac4s.alerts.conformance.Step.*
import oac4s.filter.*
import scala.concurrent.duration.*

/** A realistic mix: webhook failure rates, error counts and latency alerts for two handlers at once. */
object BillingScenario:
  final val Id = "billing"

  enum ErrorClass derives LabelCodec:
    case ConversionErrors, Timeout

  object Results extends CounterDef[Long](Scenario.metricPrefix(Id) + "webhook_handler_result", ValueKind.LongKind):
    val handler    = label[Handler]("handler")
    val outcome    = label[Result]("outcome")
    val errorClass = label[ErrorClass]("error_class")

  object Durations
      extends HistogramDef[Double](Scenario.metricPrefix(Id) + "webhook_handler_duration", Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("s"))(0.1, 0.3, 1.0, 5.0)):
    val handler = label[Handler]("handler")

  private val W = 1.minute

  def failureRate(h: Handler): Alert = Alert.Ratio.unsafeFrom(
    id = s"$Id-${h.toString.toLowerCase}-failure-rate",
    description = s"$h failure rate",
    signal = Signal.ratio(Results)(base = Results.handler === h, subset = Results.outcome === Result.Failed),
    window = W,
    warning = Some(Percent(2)),
    critical = Percent(5),
    minEvents = Some(20)
  )

  def conversionErrors(h: Handler): Alert = Alert.Count.unsafeFrom(
    id = s"$Id-${h.toString.toLowerCase}-conversion-errors",
    description = s"$h conversion errors",
    signal = Signal.count(Results)(
      Results.handler === h && Results.outcome === Result.Failed && Results.errorClass === ErrorClass.ConversionErrors
    ),
    window = W,
    critical = 5
  )

  def p99(h: Handler): Alert = Alert.Measure.unsafeFrom(
    id = s"$Id-${h.toString.toLowerCase}-p99",
    description = s"$h p99 latency",
    signal = Signal.quantile(Durations)(0.99, Durations.handler === h),
    window = W,
    warning = Some(0.5),
    critical = 2.0,
    minEvents = Some(10)
  )

  def slow(h: Handler): Alert = Alert.Ratio.unsafeFrom(
    id = s"$Id-${h.toString.toLowerCase}-slow",
    description = s"$h slower than 300ms",
    signal = Signal.fractionAbove(Durations)(0.3, Durations.handler === h),
    window = W,
    critical = Percent(10)
  )

  def mean(h: Handler): Alert = Alert.Measure.unsafeFrom(
    id = s"$Id-${h.toString.toLowerCase}-mean",
    description = s"$h mean latency",
    signal = Signal.mean(Durations)(Durations.handler === h),
    window = W,
    critical = 1.0
  )

  private val alerts =
    Handler.values.toList.flatMap(h => List(failureRate(h), conversionErrors(h), p99(h), slow(h), mean(h)))

  private val invOk  = List(Results.handler := Handler.Invoice, Results.outcome := Result.Ok)
  private val invErr = List(Results.handler := Handler.Invoice, Results.outcome := Result.Failed, Results.errorClass := ErrorClass.ConversionErrors)
  private val invOth = List(Results.handler := Handler.Invoice, Results.outcome := Result.Failed, Results.errorClass := ErrorClass.Timeout)
  private val refErr = List(Results.handler := Handler.Refund, Results.outcome := Result.Failed, Results.errorClass := ErrorClass.Timeout)
  private val invLat = List(Durations.handler := Handler.Invoice)
  private val refLat = List(Durations.handler := Handler.Refund)

  private val Inv = Handler.Invoice

  val scenario = Scenario(
    Id,
    "webhook failure rates, error counts and latency for two handlers",
    alerts,
    Set(Feature.Ratio, Feature.MinEvents, Feature.Count, Feature.Quantile(0.99), Feature.FractionAbove, Feature.Mean)
  )(
    emit(e =>
      List(invOk, invErr, invOth, refErr).traverse_(l => e.add(Results)(0L, l*)) *>
        List(invLat, refLat).traverse_(l => e.record(Durations)(List(0.05), l*))
    ),
    Advance(70.seconds), // the latency baseline has left the window
    expect(),
    emit { e =>
      // Invoice: 40 events, 20 failed (8 conversion errors) -> 50% failures, above the 20-event cutoff.
      e.add(Results)(20L, invOk*) *> e.add(Results)(8L, invErr*) *> e.add(Results)(12L, invOth*) *>
        // Refund: 100% failures but only 5 events -> below the cutoff.
        e.add(Results)(5L, refErr*) *>
        // Invoice latency: 10 x 50ms, 10 x 3s -> p99 ~4.9s, 50% slower than 300ms, mean ~1.5s.
        e.record(Durations)(List.fill(10)(0.05) ++ List.fill(10)(3.0), invLat*) *>
        // Refund latency: all fast.
        e.record(Durations)(List.fill(5)(0.05), refLat*)
    },
    expectWithin(10.seconds)(
      Instance.warning(failureRate(Inv)),
      Instance.critical(failureRate(Inv)),
      Instance.critical(conversionErrors(Inv)),
      Instance.warning(p99(Inv)),
      Instance.critical(p99(Inv)),
      Instance.critical(slow(Inv)),
      Instance.critical(mean(Inv))
    ),
    hold(20.seconds)(
      Instance.warning(failureRate(Inv)),
      Instance.critical(failureRate(Inv)),
      Instance.critical(conversionErrors(Inv)),
      Instance.warning(p99(Inv)),
      Instance.critical(p99(Inv)),
      Instance.critical(slow(Inv)),
      Instance.critical(mean(Inv))
    )
  )
