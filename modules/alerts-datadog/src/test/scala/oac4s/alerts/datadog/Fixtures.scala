package oac4s.alerts.datadog

import oac4s.{Buckets, CounterDef, HistogramDef, LabelCodec, LabelKey, StringValued, ValueKind}
import oac4s.alerts.*
import oac4s.filter.*
import scala.concurrent.duration.*

enum Handler derives LabelCodec:
  case InvoiceEventHandler, RefundEventHandler

enum Outcome(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok     extends Outcome("ok")
  case Failed extends Outcome("failed")

object Results extends CounterDef[Long]("billing.webhook_result", ValueKind.LongKind):
  val handler = label[Handler]("handler")
  val outcome = label[Outcome]("outcome")

object Latency extends HistogramDef[Double]("billing.webhook_duration", Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("s"))(0.1, 0.3, 1.0)):
  val handler = label[Handler]("handler")

val HandlerKey = LabelKey[Handler]("handler")

object Requests extends CounterDef[Long]("billing.requests", ValueKind.LongKind):
  val handler = label(HandlerKey)

object Payload extends HistogramDef[Double]("billing.payload", Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("By"))(100.0, 1000.0)):
  val handler = label(HandlerKey)

object Fixtures:
  val inv = Results.handler === Handler.InvoiceEventHandler

  val failureRate = Alert.Ratio.unsafeFrom(
    id = "failure-rate",
    description = "Invoice failure rate",
    signal = Signal.ratio(Results)(base = inv, subset = Results.outcome === Outcome.Failed),
    window = 15.minutes,
    warning = Some(Percent(2)),
    critical = Percent(5),
    minEvents = Some(20)
  )

  val errors = Alert.Count.unsafeFrom(
    id = "errors",
    description = "Failures",
    signal = Signal.count(Results)(Results.outcome === Outcome.Failed && Results.handler.in(Handler.InvoiceEventHandler, Handler.RefundEventHandler)),
    window = 1.hour,
    critical = 5,
    labels = Map("team" -> "billing")
  )

  val p99 = Alert.Measure.unsafeFrom(
    id = "p99",
    description = "p99 latency",
    signal = Signal.quantile(Latency)(0.99, Latency.handler === Handler.InvoiceEventHandler),
    window = 5.minutes,
    warning = Some(0.5),
    critical = 2.0
  )

  val slow = Alert.Ratio.unsafeFrom(
    id = "slow",
    description = "slower than 300ms",
    signal = Signal.fractionAbove(Latency)(0.3, Filter.All()),
    window = 5.minutes,
    critical = Percent(10)
  )

  val mean = Alert.Measure.unsafeFrom(
    id = "mean",
    description = "mean latency",
    signal = Signal.mean(Latency)(Filter.All()),
    window = 10.minutes,
    critical = 1.0,
    minEvents = Some(50)
  )

  val idle = Alert.Count.unsafeFrom(
    id = "idle",
    description = "no webhooks",
    signal = Signal.count(Latency)(Filter.All()),
    window = 30.minutes,
    critical = 1,
    comparator = Comparator.Below
  )

  val all = List(failureRate, errors, p99, slow, mean, idle)

  private val failed = Signal.count(Results)(Results.outcome === Outcome.Failed)

  val weekOverWeek = Alert.Expr.unsafeFrom(
    id = "failures-week-over-week",
    description = "failures vs a week ago",
    signal = failed / failed.shifted(7.days),
    window = 1.hour,
    critical = 2
  )

  val failurePercent = Alert.Expr.unsafeFrom(
    id = "failure-percent",
    description = "failure percentage",
    signal = (failed.orZero / Signal.count(Results)(Filter.All()) * 100).clampMax(100),
    window = 15.minutes,
    critical = 5
  )

  val bytesPerRequest = Alert.Expr.unsafeFrom(
    id = "bytes-per-request",
    description = "payload bytes per request",
    signal = Signal.sum(Payload)(Filter.All()) / Signal.count(Requests)(Filter.All()),
    window = 5.minutes,
    critical = 1000,
    groupBy = List(HandlerKey)
  )

  val perMinute = Alert.Expr.unsafeFrom(
    id = "results-per-minute",
    description = "results per minute",
    signal = Signal.perMinute(Signal.count(Results)(Filter.All())),
    window = 5.minutes,
    critical = 100
  )

  val exprs = List(weekOverWeek, failurePercent, bytesPerRequest, perMinute)
