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
- **Bounded cardinality by default.** Label values come from closed enums (`derives LabelCodec`), and `maxSeries`
  gives an upper bound on the number of series. `label[String]` opts into an open label for values only known at
  runtime (JVM pool or GC names); `maxSeries` is then `None`.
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
  ctr <- alg.unsafeCounter(WebhookHandlerResult) // or alg.counter(...): Either[String, F[...]], Left on duplicate label keys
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

An `Alert` is an `Alert.Count` (raw-count thresholds), an `Alert.Ratio` (`Percent` thresholds, plus an optional
`minEvents` cutoff) or an `Alert.Measure` (a histogram quantile or mean, thresholds in the metric's own type). All
support `===` / `=!=` / `in` / `&&` filters, warning and critical thresholds, `Above` / `Below` comparators and
`pendingFor`. Alerts are only built through validating factories: `from` returns an `Either`, and `unsafeFrom`
throws for statically known definitions.

## Documentation

The full guide lives in [`docs-src/`](docs-src) and is built into a VitePress site:

| Topic | Page |
|---|---|
| Introduction, getting started | [`introduction.md`](docs-src/introduction.md), [`getting-started.md`](docs-src/getting-started.md) |
| Counters, histograms, gauges, typed values, contextual labels, otel4s | [`metrics/`](docs-src/metrics) |
| Alerts, signals, grouping and missing data, composite signals | [`alerts/`](docs-src/alerts) |
| Grafana alert rules, Datadog monitors | [`backends/`](docs-src/backends) |
| Dashboards and their Grafana renderer | [`dashboards/`](docs-src/dashboards) |
| Testkit and conformance | [`testing/`](docs-src/testing) |
| Lock dir provisioner, Pulumi (Besom) | [`provisioning/`](docs-src/provisioning) |
| JVM, keypool and Cats Effect blocks, `sbt-oac4s-semconv` | [`blocks/`](docs-src/blocks) |
| Example walkthrough, extending oac4s | [`example/walkthrough.md`](docs-src/example/walkthrough.md), [`extending.md`](docs-src/extending.md) |

## Modules

All library modules live under `modules/`; a runnable end-to-end example is in [`example/`](example/README.md).

| Module              | Purpose                                                                       | Status   |
|---------------------|-------------------------------------------------------------------------------|----------|
| `core`              | `CounterDef`, `HistogramDef`, `GaugeDef`, `UpDownCounterDef`, closed-set, open (`String`) and shared (`LabelKey`) labels, and an algebra for each | ✅ |
| `context`           | Fills shared labels from the ambient scope (`LabelScope`, `withScope`)        | ✅       |
| `otel4s`            | Metrics backend on [otel4s](https://github.com/typelevel/otel4s) (OTLP): counters, histograms, gauges and up-down counters | ✅ |
| `squants`           | Typed metric values from [squants](https://github.com/typelevel/squants), any unit of measure | ✅ |
| `coulomb`           | Typed metric values from [coulomb](https://github.com/erikerlandson/coulomb), any unit, converted between compatible units | ✅ |
| `cats-effect`       | `LabelScope` on `IOLocal`                                                     | ✅       |
| `cats-mtl`          | `LabelScope` on a cats-mtl `Local` (tagless final, `Kleisli`, ...)            | ✅       |
| `alerts`            | Backend-neutral alert model and the `AlertRenderer[Out]` interface            | ✅       |
| `alerts-testkit`    | In-memory metrics plus alert evaluation with a manually advanced clock        | ✅       |
| `alerts-conformance` | Backend-neutral alert scenarios; the testkit is the reference, backends run the same suite | ✅ |
| `filter`            | Backend-neutral label filter AST (`===`, `=!=`, `in`, `&&`)                 | ✅       |
| `signal`            | What is measured over a window (`count`, `ratio`, `quantile`, ...); shared by alerts and dashboards | ✅ |
| `promql`            | Translates filters and signals to PromQL; Prometheus metric naming           | ✅       |
| `alerts-grafana`    | Grafana-managed alert rules via the Grafana Foundation SDK (Prometheus data sources) | ✅  |
| `alerts-datadog`    | Datadog monitors via the official `datadog-api-client` models                 | ✅       |
| `grafana`           | Grafana data sources and UIDs, shared by alert and dashboard renderers        | ✅       |
| `dashboards`        | Backend-neutral dashboards: variables on shared label keys, widgets over signals | ✅    |
| `dashboards-grafana`| Grafana dashboards via the Grafana Foundation SDK (Prometheus data sources)   | ✅       |
| `grafana-provisioner` | Plan/apply a committed lock dir of dashboards and rule groups to Grafana over its HTTP API | ✅ |
| `grafana-besom`     | Provision the same folders, dashboards and rule groups with Pulumi through Besom | ✅     |
| `sbt-oac4s-semconv` | sbt plugin generating metric definitions from OpenTelemetry semantic convention YAML | ✅ |
| `blocks/jvm-metrics` | JVM runtime metric definitions, generated from the semconv JVM model          | ✅       |
| `blocks/jvm-alerts` | Configurable JVM alerts with sane defaults (heap after GC, GC overhead, CPU, ...) | ✅  |
| `blocks/jvm-dashboard` | Configurable JVM dashboard with sane defaults                             | ✅       |
| `blocks/keypool-*`  | keypool connection pool metrics, alerts and dashboard                          | ✅       |
| `blocks/cats-effect-*` | Cats Effect IO runtime metrics, alerts and dashboard                       | ✅       |
| `prometheus`        | Native Prometheus client metrics backend                                      | planned  |
| `datadog4s`         | Metrics backend on datadog4s                                                  | planned  |
| `zio`               | `LabelScope` on `FiberRef`, metrics on zio-telemetry                          | planned  |


Artifacts are published under organization `oac4s` with the sbt project id in lowercase, e.g.
`"oac4s" %% "alertsgrafana"`.

## Build

Scala 3.9, sbt 2.1.

```sh
sbt test
sbt "alertsGrafana/Test/runMain oac4s.alerts.grafana.printRules"   # print example rule group JSON
sbt grafanaGenerate                                               # render example alerts/dashboards into example/grafana/generated
sbt grafanaPlan / grafanaApply                                    # dry run / apply them to the example Grafana (example/README.md)
```

Documentation (every Scala snippet is compiled and run by mdoc):

```sh
sbt docs/mdoc          # docs-src/ -> docs/
npm ci
npm run docs:dev       # or docs:build, output in docs/.vitepress/dist
```
