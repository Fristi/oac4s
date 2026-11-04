# oac4s — Observability as Code for Scala

Define your metrics **and** the alerts on them once, as type-checked Scala values. Use the same definitions to
emit metrics from your app, render alert rules for your monitoring backend, and unit-test those alerts without
running any infrastructure.

## Why

Most setups keep metrics in application code and alerts in a separate repo, often in another language (YAML,
Terraform, CDK). Label names drift, typos in label values end up in alert rules that never fire, and nobody
tests alerts until there's an incident. oac4s keeps both in one place, and the compiler checks them:

- **One source of truth.** A `CounterDef` is a pure description. It is used to create the runtime instrument
  and to declare alerts.
- **Bounded cardinality by construction.** Label values come from closed enums (`derives LabelCodec`). Free-form
  strings are deliberately unsupported, and `maxSeries` gives an upper bound on the number of series.
- **Labels are scoped to their metric.** A label from one metric can't be used to record or filter another
  metric. That mistake fails to compile.
- **Backend-neutral.** Both metrics and alerts are abstract models, with pluggable backends and renderers.
- **Testable alerts.** An in-memory runtime with a manual clock lets you assert which alerts fire, at what
  severity and when.

## Example

```scala
import oac4s.*
import oac4s.alerts.*
import scala.concurrent.duration.*

enum Handler derives LabelCodec:
  case InvoiceEventHandler, RefundEventHandler

enum Outcome(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok     extends Outcome("ok")
  case Failed extends Outcome("failed")

object WebhookHandlerResult
    extends CounterDef[Long]("billing_service.webhook_handler_result", ValueKind.LongKind):
  val handler = label[Handler]("handler")
  val outcome = label[Outcome]("outcome")

// Emit (any CounterAlgebra backend)
for
  ctr <- alg.counter(WebhookHandlerResult)
  _   <- alg.inc(ctr, WebhookHandlerResult.handler := Handler.InvoiceEventHandler, WebhookHandlerResult.outcome := Outcome.Ok)
yield ()

// Alert on the same definition
val failureRate = Alert.Ratio.unsafeFrom( // or Alert.Ratio.from(...): Either[String, Alert.Ratio]
  id          = "invoice-webhook-failure-rate",
  description = "Invoice webhook failure rate",
  signal      = Signal.ratio(WebhookHandlerResult)(
                  base   = WebhookHandlerResult.handler === Handler.InvoiceEventHandler,
                  subset = WebhookHandlerResult.outcome === Outcome.Failed),
  window      = 15.minutes,
  warning     = Some(Percent(2)),   // ratio thresholds are compile-time checked Percents
  critical    = Percent(5),
  minEvents   = Some(20)            // ignore low-traffic windows
)
```

An `Alert` is either an `Alert.Count` (raw-count thresholds) or an `Alert.Ratio` (`Percent` thresholds, plus an
optional `minEvents` cutoff). Both support `===` / `=!=` / `in` / `&&` filters, warning and critical thresholds,
`Above` / `Below` comparators and `pendingFor`. Alerts are only built through validating factories: `from`
returns an `Either`, and `unsafeFrom` throws for statically known definitions.

## Modules

| Module              | Purpose                                                                       | Status   |
|---------------------|-------------------------------------------------------------------------------|----------|
| `core`              | `CounterDef`, closed-set labels, the `CounterAlgebra[F]` backend interface    | ✅       |
| `otel4s`            | Metrics backend on [otel4s](https://github.com/typelevel/otel4s) (OTLP)       | ✅       |
| `alerts`            | Backend-neutral alert model and the `AlertRenderer[Out]` interface            | ✅       |
| `alerts-testkit`    | In-memory metrics plus alert evaluation with a manually advanced clock        | ✅       |
| `alerts-prometheus` | Renders alerts to Prometheus rule files (also works with Mimir / Grafana Cloud) | ✅     |
| `prometheus`        | Native Prometheus client metrics backend                                      | planned  |
| `datadog4s`         | Metrics backend on datadog4s                                                  | planned  |
| `alerts-datadog`    | Renders alerts to Datadog monitors                                            | planned  |

To add a metrics backend, implement `CounterAlgebra[F]`. To add an alert target, implement `AlertRenderer[Out]`.

## Prometheus rules

```scala
PrometheusRenderer.render("billing", List(failureRate))       // YAML string
PrometheusRenderer.writeTo(path, "billing", List(failureRate))
```

Metric names follow Prometheus' OTLP translation (for example `..._total` and unit suffixes), so rules match
metrics exported through otel4s. Each threshold becomes one rule, labelled `severity` and `alert_id`.

## Testing alerts

```scala
for
  rt  <- TestAlertRuntime.manual[IO](List(failureRate))
  alg  = TestCounterAlgebra[IO](rt.recorder)
  ctr <- alg.counter(WebhookHandlerResult)
  _   <- alg.add(ctr, 30L, WebhookHandlerResult.handler := Handler.InvoiceEventHandler,
                         WebhookHandlerResult.outcome := Outcome.Failed)
  _   <- rt.advance(1.minute)
  f   <- rt.firing   // Set(("invoice-webhook-failure-rate", Critical), (..., Warning))
yield ...
```

The testkit evaluates exactly what the Prometheus renderer emits, without Prometheus' `increase()`
extrapolation. It also exposes per-rule `states` (Inactive / Pending / Firing), a transition `history` and the
current signal `value`. An end-to-end suite (`alerts-prometheus`, needs Docker) runs one scenario through both the
testkit and a real Prometheus, fed via otel4s and OTLP, and checks that the same alerts fire in each.

## Build

Scala 3.9, sbt 2.

```sh
sbt test
sbt "alertsPrometheus/Test/runMain oac4s.alerts.prometheus.printRules"   # print example rules
```
