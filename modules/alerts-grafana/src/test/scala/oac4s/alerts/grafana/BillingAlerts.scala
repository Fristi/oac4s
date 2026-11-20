package oac4s.alerts.grafana

import oac4s.{Buckets, CounterDef, HistogramDef, LabelCodec, StringValued, ValueKind}
import oac4s.alerts.*
import oac4s.filter.*
import scala.concurrent.duration.*

/** Wire value = case name. */
enum Handler derives LabelCodec:
  case InvoiceEventHandler, RefundEventHandler

/** Wire value chosen explicitly per case. */
enum Outcome(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok     extends Outcome("ok")
  case Failed extends Outcome("failed")

enum ErrorClass derives LabelCodec:
  case ConversionErrors, Timeout

/** Shared metric definition: used by application code to emit, and by alert definitions below. */
object WebhookHandlerResult
    extends CounterDef[Long](
      "billing_service.webhook_handler_result",
      ValueKind.LongKind,
      Some("Result of webhook handler invocations")
    ):
  val handler    = label[Handler]("handler")
  val outcome    = label[Outcome]("outcome")
  val errorClass = label[ErrorClass]("error_class")

/** Handler latency, recorded in seconds. */
object WebhookHandlerDuration
    extends HistogramDef[Double](
      "billing_service.webhook_handler_duration",
      Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("s"))(0.1, 0.3, 1.0, 5.0),
      Some("Duration of webhook handler invocations")
    ):
  val handler = label[Handler]("handler")

/** The two alerts from the original CDK config, parameterised by handler for testing. */
object BillingAlerts:
  def failureRate(h: Handler, id: String = "invoice-webhook-failure-rate"): Alert =
    Alert.Ratio.unsafeFrom(
      id = id,
      description = s"$h failure rate",
      signal = Signal.ratio(WebhookHandlerResult)(
        base = WebhookHandlerResult.handler === h,
        subset = WebhookHandlerResult.outcome === Outcome.Failed
      ),
      window = 15.minutes,
      warning = Some(Percent(2)),
      critical = Percent(5),
      minEvents = Some(20) // only alert with at least 20 events in the window
    )

  def conversionErrors(h: Handler, id: String = "invoice-webhook-conversion-errors"): Alert =
    Alert.Count.unsafeFrom(
      id = id,
      description = s"$h conversion/validation errors",
      signal = Signal.count(WebhookHandlerResult)(
        WebhookHandlerResult.handler === h &&
          WebhookHandlerResult.outcome === Outcome.Failed &&
          WebhookHandlerResult.errorClass === ErrorClass.ConversionErrors
      ),
      window = 15.minutes,
      critical = 5
    )

  val all: List[Alert] =
    List(failureRate(Handler.InvoiceEventHandler), conversionErrors(Handler.InvoiceEventHandler))

/** Latency alerts on [[WebhookHandlerDuration]]. */
object LatencyAlerts:
  def p99(h: Handler, id: String = "invoice-webhook-p99"): Alert =
    Alert.Measure.unsafeFrom(
      id = id,
      description = s"$h p99 latency",
      signal = Signal.quantile(WebhookHandlerDuration)(0.99, WebhookHandlerDuration.handler === h),
      window = 5.minutes,
      warning = Some(0.5),
      critical = 2.0,
      minEvents = Some(10)
    )

  def slow(h: Handler, id: String = "invoice-webhook-slow"): Alert =
    Alert.Ratio.unsafeFrom(
      id = id,
      description = s"$h requests slower than 300ms",
      signal = Signal.fractionAbove(WebhookHandlerDuration)(0.3, WebhookHandlerDuration.handler === h),
      window = 5.minutes,
      critical = Percent(10)
    )

  def mean(h: Handler, id: String = "invoice-webhook-mean"): Alert =
    Alert.Measure.unsafeFrom(
      id = id,
      description = s"$h mean latency",
      signal = Signal.mean(WebhookHandlerDuration)(WebhookHandlerDuration.handler === h),
      window = 5.minutes,
      critical = 1.0
    )

  val all: List[Alert] =
    List(p99(Handler.InvoiceEventHandler), slow(Handler.InvoiceEventHandler), mean(Handler.InvoiceEventHandler))
