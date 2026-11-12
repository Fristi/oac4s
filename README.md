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
import oac4s.filter.*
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
| `core`              | `CounterDef`, closed-set and shared (`LabelKey`) labels, `CounterAlgebra[F]`  | ✅       |
| `context`           | Fills shared labels from the ambient scope (`LabelScope`, `withScope`)        | ✅       |
| `otel4s`            | Metrics backend on [otel4s](https://github.com/typelevel/otel4s) (OTLP)       | ✅       |
| `squants`           | Typed counter values from [squants](https://github.com/typelevel/squants), any unit of measure | ✅ |
| `coulomb`           | Typed counter values from [coulomb](https://github.com/erikerlandson/coulomb), any unit, converted between compatible units | ✅ |
| `cats-effect`       | `LabelScope` on `IOLocal`                                                     | ✅       |
| `cats-mtl`          | `LabelScope` on a cats-mtl `Local` (tagless final, `Kleisli`, ...)            | ✅       |
| `alerts`            | Backend-neutral alert model and the `AlertRenderer[Out]` interface            | ✅       |
| `alerts-testkit`    | In-memory metrics plus alert evaluation with a manually advanced clock        | ✅       |
| `filter`            | Backend-neutral label filter AST (`===`, `=!=`, `in`, `&&`)                 | ✅       |
| `promql`            | Translates filters and counter selections to PromQL; Prometheus metric naming | ✅       |
| `alerts-grafana`    | Grafana-managed alert rules via the Grafana Foundation SDK (Prometheus data sources) | ✅  |
| `prometheus`        | Native Prometheus client metrics backend                                      | planned  |
| `datadog4s`         | Metrics backend on datadog4s                                                  | planned  |
| `alerts-datadog`    | Renders alerts to Datadog monitors                                            | planned  |
| `zio`               | `LabelScope` on `FiberRef`, metrics on zio-telemetry                          | planned  |

To add a metrics backend, implement `CounterAlgebra[F]`. To add an alert target, implement `AlertRenderer[Out]`.

## Contextual labels

Some dimensions depend on *where* in the application a metric is recorded, such as the tenant, region or entry
point. They are set once, higher up (e.g. in middleware), and inherited by everything running in that fiber. A
shared `LabelKey` defines such a dimension, and each metric that has it declares `label(key)`:

```scala
enum Tenant derives LabelCodec:
  case Acme, Globex

val TenantKey = LabelKey[Tenant]("tenant")

object Requests extends CounterDef[Long]("http.requests", ValueKind.LongKind):
  val route  = label[Route]("route")
  val tenant = label(TenantKey)        // an ordinary label: counts in maxSeries, usable in alert filters

import oac4s.context.*                 // `:=` on keys
import oac4s.catseffect.*              // or oac4s.catsmtl.* with LocalLabelScope.fromLocal[F]

for
  scope <- IOLocalLabelScope.create
  alg    = Otel4sCounterAlgebra[IO](meter).withScope(scope)
  c     <- alg.counter(Requests)
  _     <- scope.scoped(TenantKey := Tenant.Acme)(
             alg.inc(c, Requests.route := Route.Home))   // recorded with route=Home, tenant=Acme
yield ()
```

Declaring the dimension is a definition concern (core); filling it from the fiber scope is a separate, opt-in
runtime concern (`context` + an effect module). `withScope` decorates any `CounterAlgebra`, so the otel4s backend and
the testkit both work with it. Only metrics that declared a key pick it up. If the key isn't in scope the label is
omitted, and a value passed explicitly wins over the scope. Child fibers inherit their parent's scope, and nothing a
child sets leaks back.

## Typed values

Backends only record `Long` and `Double`. To record a richer type, `contramap` a primitive kind onto it. You can
also attach the OpenTelemetry (UCUM) unit, which is then used for the exported instrument and the Prometheus metric
name unless the `CounterDef` sets `unit` explicitly:

```scala
final case class Bytes(n: Long)
val BytesKind: ValueKind[Bytes] = ValueKind.LongKind.contramap[Bytes](_.n).withUnit("By")

object ResponseSize extends CounterDef[Bytes]("http.response.size", BytesKind)   // http_response_size_bytes_total
alg.add(ctr, Bytes(512))
```

`add` accepts any value with an `Accepts[A, B]` instance and converts it to the counter's type `A` first. Core
covers `A` itself, its subtypes and `Int` literals; modules add more.

The `squants` and `coulomb` modules work for any unit through generic `long` / `double` kinds. You pick the unit to
record in and its UCUM name; values in any compatible unit are converted:

```scala
// squants: any unit of the dimension is accepted
import oac4s.squants.SquantsKinds
object Sent extends CounterDef[Information]("net.sent", SquantsKinds.long(Bytes, "By"))
alg.add(ctr, Kibibytes(2))                                // recorded as 2048 By

// coulomb: any convertible unit is accepted with the import, other dimensions don't compile
import oac4s.coulomb.CoulombKinds
import oac4s.coulomb.given
object Sent extends CounterDef[Quantity[Long, Byte]]("net.sent", CoulombKinds.long[Byte]("By"))
alg.add(ctr, 2048L.withUnit[Byte])
alg.add(ctr, 2L.withUnit[Kilo * Byte])                    // recorded as 2000 By
alg.add(ctr, 1L.withUnit[Second])                         // does not compile
```

`inc` needs a `Numeric[A]`, so for typed kinds use `add` with an explicit quantity.

## Grafana alert rules

`alerts-grafana` builds Grafana-managed alert rules with the
[Grafana Foundation SDK](https://github.com/grafana/grafana-foundation-sdk). Each rule queries a typed data
source, and the data source's type fixes the query language. Only data sources with a `SignalQuery` compiler are
accepted, so an unsupported pairing fails to compile. Prometheus (PromQL) is supported today. SQL sources such as
Postgres and MySQL can be added later as new `GrafanaDatasource` cases.

```scala
import oac4s.alerts.grafana.*

val renderer = GrafanaAlertRenderer(GrafanaDatasource.Prometheus(uid = "prom"), folderUid = "billing")
renderer.render("billing", List(failureRate))       // SDK RuleGroup
renderer.renderJson("billing", List(failureRate))   // body for PUT /api/v1/provisioning/folder/{uid}/rule-groups/{group}
```

Each threshold becomes one rule, labelled `severity` and `alert_id`. Query `A` is the signal in PromQL. A
`minEvents` cutoff makes it return no data, and no data counts as OK. Query `B` is a Grafana threshold expression
on `A`. Metric names follow Prometheus' OTLP translation (for example `..._total` and unit suffixes), so queries
match metrics exported through otel4s.

Filters are a backend-neutral AST in `oac4s.filter`. `oac4s.promql` translates them to PromQL label matchers.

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

The testkit evaluates exactly the PromQL that `alerts-grafana` queries, without Prometheus' `increase()`
extrapolation. It also exposes per-rule `states` (Inactive / Pending / Firing), a transition `history` and the
current signal `value`. An end-to-end suite (`alerts-grafana`, needs Docker) runs one scenario through both the
testkit and a single `grafana/otel-lgtm` container (Grafana evaluating against its bundled Prometheus), fed via
otel4s and OTLP, and checks that the same alerts fire in each.

## Build

Scala 3.9, sbt 2.

```sh
sbt test
sbt "alertsGrafana/Test/runMain oac4s.alerts.grafana.printRules"   # print example rule group JSON
```
