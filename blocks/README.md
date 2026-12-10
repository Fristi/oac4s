# Blocks

Ready-made metric definitions, alerts and dashboards for well-known instrumentation. Each block is a separate
project, so you can take only what you need: the metrics with your own alerts, or the dashboard without the alerts.

| Project              | Directory              | What                                                                       |
|----------------------|------------------------|----------------------------------------------------------------------------|
| `blocksJvmMetrics`   | `blocks/jvm-metrics`   | `JvmMemoryUsed`, `JvmGcDuration`, `JvmThreadCount`, ...: generated from the semconv JVM model |
| `blocksJvmAlerts`    | `blocks/jvm-alerts`    | `JvmAlerts.from(JvmAlertsConfig(...))`, depends on `blocksJvmMetrics`       |
| `blocksJvmDashboard` | `blocks/jvm-dashboard` | `JvmDashboard.from(JvmDashboardConfig(...))`, depends on `blocksJvmMetrics` |
| `blocksKeypoolMetrics`   | `blocks/keypool-metrics`   | `KeypoolResourceCount`, `KeypoolAcquireDuration`, ...: generated from YAML matching keypool-otel4s |
| `blocksKeypoolAlerts`    | `blocks/keypool-alerts`    | `KeypoolAlerts.from(KeypoolAlertsConfig(...))`, depends on `blocksKeypoolMetrics` |
| `blocksKeypoolDashboard` | `blocks/keypool-dashboard` | `KeypoolDashboard.from(KeypoolDashboardConfig(...))`, depends on `blocksKeypoolMetrics` |
| `blocksCatsEffectMetrics`   | `blocks/cats-effect-metrics`   | `CatsEffectRuntimeCpuStarvationCount`, `CatsEffectRuntimeWstpComputeThreadCount`, ...: generated from YAML matching otel4s `IORuntimeMetrics` |
| `blocksCatsEffectAlerts`    | `blocks/cats-effect-alerts`    | `CatsEffectAlerts.from(CatsEffectAlertsConfig(...))`, depends on `blocksCatsEffectMetrics` |
| `blocksCatsEffectDashboard` | `blocks/cats-effect-dashboard` | `CatsEffectDashboard.from(CatsEffectDashboardConfig(...))`, depends on `blocksCatsEffectMetrics` |

## Documentation

- [Overview](../docs-src/blocks/overview.md): depending on blocks, combining them with your own alerts, rendering
- [JVM](../docs-src/blocks/jvm.md), [keypool](../docs-src/blocks/keypool.md),
  [Cats Effect](../docs-src/blocks/cats-effect.md): instrumentation setup, metrics, every config option and default
- [sbt-oac4s-semconv](../docs-src/blocks/semconv-plugin.md): plugin settings, generated code, writing your own YAML

To upgrade the JVM semconv model, replace `jvm-metrics/semconv/metrics.yaml` and `registry.yaml` (currently v1.45.0) with the files from
[semantic-conventions](https://github.com/open-telemetry/semantic-conventions/tree/main/model/jvm) and rebuild.
`cd sbt-oac4s-semconv && sbt test` runs the generator's tests.
