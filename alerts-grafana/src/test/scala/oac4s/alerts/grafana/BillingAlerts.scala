package oac4s.alerts.grafana

import oac4s.{CounterDef, LabelCodec, StringValued, ValueKind}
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
