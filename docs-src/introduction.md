# What is oac4s?

oac4s (Observability as Code for Scala) lets you define your metrics **and** the alerts and dashboards on them once,
as type-checked Scala values. The same definitions are used to emit metrics from your app, to render alert rules
and dashboards for your monitoring backend, and to unit-test alerts without running any infrastructure.

## The problem

Most setups keep metrics in application code and alerts in a separate repository, often in another language (YAML,
Terraform, CDK). Over time:

- label names drift between the code that records and the rules that query,
- a typo in a label value ends up in an alert rule that never fires,
- nobody tests alerts until there is an incident,
- unbounded label values (user ids, URLs) blow up the number of series.

## Design principles

- **One source of truth.** A `CounterDef` (or `HistogramDef`, `GaugeDef`, `UpDownCounterDef`) is a pure
  description. It creates the runtime instrument and declares alerts and dashboard widgets.
- **Bounded cardinality by default.** Label values come from closed enums (`derives LabelCodec`), and `maxSeries`
  gives an upper bound on the number of series. `label[String]` opts into an open label for values only known at
  runtime (JVM pool or GC names); `maxSeries` is then `None`.
- **Labels are scoped to their metric.** A label from one metric can't be used to record or filter another metric.
  That mistake fails to compile.
- **Backend-neutral.** Metrics, alerts and dashboards are abstract models with pluggable backends and renderers.
- **Testable alerts.** An in-memory runtime with a manual clock lets you assert which alerts fire, at what severity
  and when. A conformance suite checks that real backends agree with it.
- **Errors as values.** Definitions are validated by `from` factories returning `Either[String, A]`. `unsafeFrom`
  throws, for statically known definitions.

## How the pieces fit

```
             CounterDef / HistogramDef / GaugeDef / UpDownCounterDef   (core)
                 │                    │                     │
      record     │          alert on  │         visualize   │
                 ▼                    ▼                     ▼
  CounterAlgebra[F] ...      Alert + Signal + Filter     Dashboard + Series + Widget
  otel4s, testkit            (alerts, signal, filter)    (dashboards)
                                     │                     │
                          AlertRenderer[Out]       DashboardRenderer[Out]
                          Grafana, Datadog         Grafana
                                     │                     │
                                     └──── lock dir ───────┘
                               grafana-provisioner or Pulumi (Besom)
```

## Modules

| Module                 | Purpose |
|------------------------|---------|
| `core`                 | `CounterDef`, `HistogramDef`, `GaugeDef`, `UpDownCounterDef`, closed, open and shared (`LabelKey`) labels, and an algebra for each |
| `context`              | Fills shared labels from the ambient scope (`LabelScope`, `withScope`) |
| `cats-effect`          | `LabelScope` on `IOLocal` |
| `cats-mtl`             | `LabelScope` on a cats-mtl `Local` (tagless final, `Kleisli`, ...) |
| `otel4s`               | Metrics backend on [otel4s](https://github.com/typelevel/otel4s) (OTLP) |
| `squants`, `coulomb`   | Typed metric values in any unit of measure |
| `filter`               | Backend-neutral label filter AST (`===`, `=!=`, `in`, `&&`) |
| `signal`               | What is measured over a window (`count`, `ratio`, `quantile`, ...), shared by alerts and dashboards |
| `promql`               | Translates filters and signals to PromQL; Prometheus metric naming |
| `alerts`               | Backend-neutral alert model and the `AlertRenderer[Out]` interface |
| `alerts-testkit`       | In-memory metrics plus alert evaluation with a manually advanced clock |
| `alerts-conformance`   | Backend-neutral alert scenarios; the testkit is the reference |
| `alerts-grafana`       | Grafana-managed alert rules via the Grafana Foundation SDK |
| `alerts-datadog`       | Datadog monitors via the official `datadog-api-client` models |
| `grafana`              | Grafana data sources and UIDs, shared by alert and dashboard renderers |
| `dashboards`           | Backend-neutral dashboards: variables on shared label keys, widgets over signals |
| `dashboards-grafana`   | Grafana dashboards via the Grafana Foundation SDK |
| `grafana-provisioner`  | Plan/apply a committed lock dir of dashboards and rule groups to Grafana |
| `grafana-besom`        | Provision the same resources with Pulumi through Besom |
| `sbt-oac4s-semconv`    | sbt plugin generating metric definitions from OpenTelemetry semantic convention YAML |
| `blocks/*`             | Ready-made JVM, keypool and Cats Effect metrics, alerts and dashboards |

Planned: a native Prometheus client backend, a datadog4s backend, and ZIO support (`LabelScope` on `FiberRef`,
metrics on zio-telemetry).

## Where to go next

- [Getting Started](/getting-started): a counter, an alert, a rendered rule and a test, end to end.
- [Metrics](/metrics/counters): every kind of metric and label.
- [Alerts](/alerts/defining-alerts) and [Dashboards](/dashboards/dashboards).
- [Blocks](/blocks/overview): monitoring for the JVM, keypool and Cats Effect out of the box.
- [Example walkthrough](/example/walkthrough): a running http4s server with Grafana.
