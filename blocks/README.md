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

## JVM

The metrics match what the [OpenTelemetry Java runtime-telemetry](https://typelevel.org/otel4s/how-to-metrics/register-jvm-runtime-metrics.html)
instrumentation exports:

```scala
OtelJava.autoConfigured[IO]()
  .flatTap(otel => Resource.fromAutoCloseable(IO(RuntimeTelemetry.create(otel.underlying))))
  .use(otel => ...)
```

`jvm-metrics/semconv/` holds `metrics.yaml` and `registry.yaml` from
[semantic-conventions v1.45.0](https://github.com/open-telemetry/semantic-conventions/tree/v1.45.0/model/jvm).
To upgrade, replace both files and rebuild.

- Enum attributes (`jvm.memory.type`, `jvm.thread.state`) become enums, `jvm.thread.daemon` a `Boolean`, and string
  attributes (`jvm.gc.name`, `jvm.memory.pool.name`) open `String` labels.
- Every metric also gets open `job` and `instance` labels: Prometheus' OTLP translation derives them from
  `service.name` and `service.instance.id`. Alerts group by them and the dashboard filters on them.
- Opt-in attributes (`jvm.gc.cause`) are left out.

### Alerts

```scala
val alerts = JvmAlerts.unsafeFrom()                    // defaults
val tuned  = JvmAlerts.unsafeFrom(JvmAlertsConfig(
  labels      = Map("team" -> "platform"),
  heapAfterGc = Some(AlertSettings(critical = 0.95, warning = Some(0.85))),
  cpu         = None,                                  // disabled
  threads     = Some(AlertSettings(critical = 2000))   // enabled
))
tuned.all                                              // List[Alert]
```

| Alert                   | Signal                                                    | Default                      |
|-------------------------|-----------------------------------------------------------|------------------------------|
| `jvm-heap-after-gc`     | heap used after the last GC / heap limit                  | warn 0.8, crit 0.9, 5m       |
| `jvm-gc-overhead`       | seconds spent in GC per second of the window              | warn 0.1, crit 0.25, 5m      |
| `jvm-cpu`               | average `jvm.cpu.recent_utilization`                      | warn 0.8, crit 0.95, 10m     |
| `jvm-file-descriptors`  | open / max file descriptors                               | off                          |
| `jvm-threads`           | live platform threads                                     | off                          |

Each alert fires after its threshold has held for `pendingFor` (5 minutes). `jvm-file-descriptors` is off because
runtime-telemetry only exports `jvm.file_descriptor.*` with its experimental metrics enabled.
`AlertSettings.FileDescriptors` has suitable thresholds.

### Dashboard

```scala
val dashboard = JvmDashboard.unsafeFrom(JvmDashboardConfig(
  uid    = "orders-jvm",
  title  = "Orders JVM",
  alerts = alerts.all   // optional: an Alerts row with each alert's signal and thresholds
))
```

Rows: Overview, Memory (heap and non-heap by pool, after-GC ratio), Garbage collection (rate, p99, heatmap, time in
GC), Threads, CPU and Classes. `JvmRow.FileDescriptors` is opt-in, like the alert. The `job` and `instance`
variables are Grafana `label_values` queries, `instance` narrowed by the selected `job`.

## Keypool

The metrics match what [keypool](https://github.com/typelevel/keypool)'s otel4s module (0.4.12+) exports with
`Otel4sMetrics.Config.default`:

```scala
val metrics = Otel4sMetrics.provider[IO](
  Otel4sMetrics.Config.default.addConstAttributes(Attribute("pool.name", "db-pool"))
)
KeyPool.Builder[IO, Key, Conn](connect).withMetricsProvider(metrics).build
```

| Metric                             | Instrument     | Labels                              |
|------------------------------------|----------------|-------------------------------------|
| `keypool.resource.count`           | up-down counter | `keypool.resource.state` (idle, used) |
| `keypool.acquire.pending`          | up-down counter |                                     |
| `keypool.acquire.duration`         | histogram, s   |                                     |
| `keypool.resource.use.duration`    | histogram, s   |                                     |
| `keypool.resource.create.duration` | histogram, s   |                                     |
| `keypool.resource.destroyed`       | counter        | `keypool.destroy.reason` (idle_timeout, max_idle, max_per_key, not_reusable, pool_closed) |

keypool publishes no semantic convention model, so `keypool-metrics/semconv/` holds hand-written YAML in the same
format, generated with the same plugin. Every metric also gets open `pool.name`, `job` and `instance` labels.
keypool doesn't set `pool.name`: add it as a constant attribute, as above, to tell pools apart.

http4s' ember client builds its connection pool internally and doesn't pass a metrics provider, so its pool can't
export these metrics. The example server pools ember clients (one connection each) in an instrumented keypool instead.

### Alerts

```scala
val alerts = KeypoolAlerts.unsafeFrom()                        // defaults
val tuned  = KeypoolAlerts.unsafeFrom(KeypoolAlertsConfig(
  groupBy     = List(KeypoolAttributes.PoolName),
  pending     = Some(AlertSettings(critical = 50, warning = Some(5))),
  notReusable = Some(AlertSettings.NotReusable)                // enabled
))
```

| Alert                     | Signal                                                     | Default                  |
|---------------------------|------------------------------------------------------------|--------------------------|
| `keypool-acquire-latency` | p99 `keypool.acquire.duration`                             | warn 0.1s, crit 0.5s, 5m |
| `keypool-pending`         | average `keypool.acquire.pending`                          | warn 1, crit 10, 5m      |
| `keypool-create-latency`  | p99 `keypool.resource.create.duration`                     | warn 1s, crit 5s, 5m     |
| `keypool-not-reusable`    | `keypool.resource.destroyed{reason=not_reusable}` per second | off                    |

Alerts group by `pool.name`, `job` and `instance`, and fire after their threshold has held for `pendingFor` (5
minutes).

### Dashboard

```scala
val dashboard = KeypoolDashboard.unsafeFrom(KeypoolDashboardConfig(alerts = alerts.all))
```

Rows: Overview, Resources (by state, pending), Acquire (p50/p99, heatmap, creates), Usage (borrows/s, use time,
heatmap) and Destroyed (by reason). Variables: `job`, `instance`, `pool_name`.

## Cats Effect

The metrics match what otel4s' [`IORuntimeMetrics`](https://typelevel.org/otel4s/instrumentation/metrics-cats-effect-io-runtime.html)
(`otel4s-instrumentation-metrics` 1.2.0) exports with `IORuntimeMetrics.Config.default`, in an `IOApp`:

```scala
OtelJava.autoConfigured[IO]()
  .flatTap(otel => IORuntimeMetrics.register[IO](runtime.metrics, IORuntimeMetrics.Config.default)(using summon, otel.meterProvider))
  .use(otel => ...)
```

| Metrics (`cats.effect.runtime.` + ...)              | Instruments                         | Labels                                  |
|-----------------------------------------------------|-------------------------------------|-----------------------------------------|
| `cpu.starvation.count`, `cpu.starvation.clock.drift.{current,max}` | counter, gauges (ms)  |                                         |
| `wstp.compute.thread.*`, `wstp.compute.fiber.*`     | gauges                              | `pool.id`                               |
| `wstp.worker.thread.{event.count,idle.duration}`    | counters (`idle.duration` in ns)    | `pool.id`, `worker.index`, `thread.event` |
| `wstp.worker.localqueue.fiber.*`                    | up-down counter (`enqueued.count`), counters | `pool.id`, `worker.index`      |
| `wstp.worker.timerheap.*`                           | up-down counter, counters, gauge (`next.due`, ns) | `pool.id`, `worker.index`, `timer.state` |
| `wstp.worker.poller.operation.*`                    | up-down counter, counter            | `pool.id`, `worker.index`, `poller.operation`, `poller.operation.status` |

otel4s publishes no semantic convention model, so `cats-effect-metrics/semconv/` holds hand-written YAML, like
keypool's. `worker.index` is an int in otel4s but a string label here. Every metric also gets open `job` and
`instance` labels. The work-stealing pool metrics exist on the JVM and Native only.

### Alerts

```scala
val alerts = CatsEffectAlerts.unsafeFrom()                           // defaults
val tuned  = CatsEffectAlerts.unsafeFrom(CatsEffectAlertsConfig(
  clockDrift      = Some(AlertSettings(critical = 500, warning = Some(50))),
  suspendedFibers = Some(AlertSettings.SuspendedFibers)              // enabled
))
```

| Alert                          | Signal                                          | Default                         |
|--------------------------------|-------------------------------------------------|---------------------------------|
| `cats-effect-cpu-starvation`   | `cpu.starvation.count` events in the window     | warn 1, crit 10, 10m, no pending |
| `cats-effect-clock-drift`      | max `cpu.starvation.clock.drift.current`, ms    | warn 100, crit 1000, 5m         |
| `cats-effect-blocked-threads`  | average `wstp.compute.thread.blocked.count`     | off                             |
| `cats-effect-suspended-fibers` | average `wstp.compute.fiber.suspended.count`    | off                             |

Alerts group by `job` and `instance`. The CPU starvation metrics have no `pool.id`, so it can't be a `groupBy` key.
100 ms is Cats Effect's default starvation threshold.

### Dashboard

```scala
val dashboard = CatsEffectDashboard.unsafeFrom(CatsEffectDashboardConfig(alerts = alerts.all))
```

Rows: Overview, CPU starvation, Compute pool, Worker threads, Local queues, Timer heaps and Pollers, after Grafana
dashboard [21487](https://grafana.com/grafana/dashboards/21487). Variables: `job`, `instance`, `pool_id`; add
`CatsEffectAttributes.WorkerIndex` to filter by worker. Each widget ignores the variables its metrics don't declare.

## sbt-oac4s-semconv

The plugin in `sbt-oac4s-semconv/` generates oac4s metric definitions from
[OpenTelemetry semantic convention](https://github.com/open-telemetry/semantic-conventions/tree/main/model) YAML.
This build loads it from source (`project/plugins.sbt`).

```scala
lazy val jvmMetrics = (project in file("jvm-metrics"))
  .enablePlugins(oac4s.semconv.Oac4sSemconvPlugin)
  .dependsOn(core)
  .settings(
    semconvSources              := Seq("metrics.yaml", "registry.yaml").map(baseDirectory.value / "semconv" / _),
    semconvPackage              := "com.example.jvm",
    semconvPrefix               := "Jvm",                // JvmAttributes, JvmMetrics
    semconvStripAttributePrefix := "jvm.",               // JvmAttributes.MemoryType, JvmMemoryUsed.memoryType
    semconvHistogramBuckets     := Map("jvm.gc.duration" -> Seq(0.01, 0.1, 1, 10)),
    semconvExtraLabels          := Seq("job", "instance")
  )
```

| Setting                       | Default                                    |                                              |
|-------------------------------|--------------------------------------------|----------------------------------------------|
| `semconvSources`              | none                                       | YAML files; `ref`s resolve across all of them |
| `semconvPackage`              | required                                   |                                              |
| `semconvPrefix`               | `Semconv`                                  | names `<prefix>Attributes` and `<prefix>Metrics` |
| `semconvStripAttributePrefix` | empty                                      | dropped from label key and label names       |
| `semconvStability`            | `stable`, `release_candidate`              | for metrics and attributes                   |
| `semconvRequirementLevels`    | `required`, `conditionally_required`, `recommended` | attributes that become labels      |
| `semconvHistogramBuckets`     | empty                                      | required for every histogram: the YAML has no bucket advice |
| `semconvExtraLabels`          | none                                       | open string labels on every metric           |
| `semconvMetrics`              | all                                        | only these metric names                      |

The generator fails the build with a message for invalid input, such as an unknown `ref`, a histogram without
buckets, or an int attribute that would become a label. `metric_value_type` picks `Long` or `Double`. Without it,
counters and up-down counters are `Long`, gauges and histograms `Double`. Deprecated metrics and enum members are
skipped. `cd sbt-oac4s-semconv && sbt test` runs the generator's tests.
