package oac4s.alerts.datadog

import oac4s.{CounterDef, HistogramDef, LabelCodec, StringValued, ValueKind}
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

object Latency extends HistogramDef[Double]("billing.webhook_duration", ValueKind.DoubleKind.withUnit("s"), List(0.1, 0.3, 1.0)):
  val handler = label[Handler]("handler")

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
