# JVM

The JVM block covers the runtime metrics of the OpenTelemetry semantic conventions (memory, GC, threads, CPU,
classes, file descriptors) as exported by the
[OpenTelemetry Java runtime-telemetry](https://typelevel.org/otel4s/how-to-metrics/register-jvm-runtime-metrics.html)
instrumentation.

```scala
libraryDependencies ++= Seq(
  "oac4s" %% "blocksjvmmetrics"   % "@VERSION@",
  "oac4s" %% "blocksjvmalerts"    % "@VERSION@",
  "oac4s" %% "blocksjvmdashboard" % "@VERSION@"
)
```

## 1. Instrument your app

Register runtime-telemetry on the OpenTelemetry SDK behind otel4s, and keep it open for the app's lifetime: it
registers its observers on creation and stops on close. From `example/server/src/main/scala/oac4s/example/server/Main.scala`:

```scala
// "io.opentelemetry.instrumentation" % "opentelemetry-runtime-telemetry" % "2.34.0-alpha"
import io.opentelemetry.instrumentation.runtimetelemetry.RuntimeTelemetry
import org.typelevel.otel4s.oteljava.OtelJava

OtelJava.autoConfigured[IO]()
  .flatTap(otel => Resource.fromAutoCloseable(IO(RuntimeTelemetry.create(otel.underlying))))
  .use(otel => ...)
```

Set `OTEL_SERVICE_NAME`: Prometheus turns it into the `job` label the alerts group by.

## 2. The metrics

`blocksJvmMetrics` is generated from `metrics.yaml` and `registry.yaml` of
[semantic-conventions v1.45.0](https://github.com/open-telemetry/semantic-conventions/tree/v1.45.0/model/jvm),
vendored in `blocks/jvm-metrics/semconv/`. To upgrade, replace both files and rebuild. Everything lives in
`oac4s.blocks.jvm.metrics`.

| Metric                          | Object                     | Instrument      | Unit                | Labels                                |
|---------------------------------|----------------------------|-----------------|---------------------|---------------------------------------|
| `jvm.memory.used`               | `JvmMemoryUsed`            | up-down counter | `By`                | `memoryType`, `memoryPoolName`        |
| `jvm.memory.committed`          | `JvmMemoryCommitted`       | up-down counter | `By`                | `memoryType`, `memoryPoolName`        |
| `jvm.memory.limit`              | `JvmMemoryLimit`           | up-down counter | `By`                | `memoryType`, `memoryPoolName`        |
| `jvm.memory.used_after_last_gc` | `JvmMemoryUsedAfterLastGc` | up-down counter | `By`                | `memoryType`, `memoryPoolName`        |
| `jvm.gc.duration`               | `JvmGcDuration`            | histogram       | `s`                 | `gcName`, `gcAction`                  |
| `jvm.thread.count`              | `JvmThreadCount`           | up-down counter | `{thread}`          | `threadDaemon`, `threadState`         |
| `jvm.class.loaded`              | `JvmClassLoaded`           | counter         | `{class}`           |                                       |
| `jvm.class.unloaded`            | `JvmClassUnloaded`         | counter         | `{class}`           |                                       |
| `jvm.class.count`               | `JvmClassCount`            | up-down counter | `{class}`           |                                       |
| `jvm.cpu.count`                 | `JvmCpuCount`              | up-down counter | `{cpu}`             |                                       |
| `jvm.cpu.time`                  | `JvmCpuTime`               | counter (Double) | `s`                |                                       |
| `jvm.cpu.recent_utilization`    | `JvmCpuRecentUtilization`  | gauge (Double)  | `1`                 |                                       |
| `jvm.file_descriptor.count`     | `JvmFileDescriptorCount`   | up-down counter | `{file_descriptor}` |                                       |
| `jvm.file_descriptor.limit`     | `JvmFileDescriptorLimit`   | up-down counter | `{file_descriptor}` |                                       |

Every metric also has `job` and `instance` labels. Values are `Long` unless marked Double. `jvm.gc.duration` uses the
bucket advice of runtime-telemetry: `0.01, 0.1, 1, 10` seconds. `jvm.file_descriptor.*` is `release_candidate` in
semconv, and runtime-telemetry only exports it with its experimental metrics enabled.

Labels and their shared keys in `JvmAttributes`:

| Key (`JvmAttributes.`) | Label key              | Type                                                                 |
|------------------------|------------------------|----------------------------------------------------------------------|
| `MemoryType`           | `jvm.memory.type`      | `JvmMemoryType`: `Heap`, `NonHeap`                                   |
| `MemoryPoolName`       | `jvm.memory.pool.name` | `String`                                                             |
| `GcName`               | `jvm.gc.name`          | `String`                                                             |
| `GcAction`             | `jvm.gc.action`        | `String`                                                             |
| `ThreadDaemon`         | `jvm.thread.daemon`    | `Boolean`                                                            |
| `ThreadState`          | `jvm.thread.state`     | `JvmThreadState`: `New`, `Runnable`, `Blocked`, `Waiting`, `TimedWaiting`, `Terminated` |
| `Job`                  | `job`                  | `String`                                                             |
| `Instance`             | `instance`             | `String`                                                             |

The opt-in `jvm.gc.cause` is left out. `JvmMetrics.all` lists every definition.

```scala mdoc
import oac4s.blocks.jvm.metrics.*

JvmMetrics.all.map(_.name)
JvmThreadCount.labels.map(_.key)
```

## 3. Alerts

```scala mdoc:silent
import oac4s.blocks.jvm.alerts.*

val defaults = JvmAlerts.unsafeFrom()
val tuned = JvmAlerts.unsafeFrom(JvmAlertsConfig(
  labels          = Map("team" -> "platform"),
  heapAfterGc     = Some(AlertSettings(critical = 0.95, warning = Some(0.85))),
  cpu             = None,                                   // disabled
  fileDescriptors = Some(AlertSettings.FileDescriptors),    // enabled with the preset
  threads         = Some(AlertSettings(critical = 2000))    // enabled
))
```

```scala mdoc
defaults.all.map(_.id)
tuned.all.map(_.id)
```

| Alert                  | Field             | Signal                                                   | Kind    | Default                      |
|------------------------|-------------------|----------------------------------------------------------|---------|------------------------------|
| `jvm-heap-after-gc`    | `heapAfterGc`     | last heap `jvm.memory.used_after_last_gc` / heap `jvm.memory.limit` | `Expr`  | warn 0.8, crit 0.9, 5m window |
| `jvm-gc-overhead`      | `gcOverhead`      | sum of `jvm.gc.duration` in the window / window seconds  | `Expr`  | warn 0.1, crit 0.25, 5m window |
| `jvm-cpu`              | `cpu`             | average `jvm.cpu.recent_utilization`                     | `Level` | warn 0.8, crit 0.95, 10m window |
| `jvm-file-descriptors` | `fileDescriptors` | last `jvm.file_descriptor.count` / last `jvm.file_descriptor.limit` | `Expr` | off (`AlertSettings.FileDescriptors`: warn 0.8, crit 0.9) |
| `jvm-threads`          | `threads`         | last `jvm.thread.count`                                  | `Level` | off                          |

Every alert fires once its threshold has held for `pendingFor`, 5 minutes by default. Pools without a maximum (such as
G1 eden) report no limit; they are close to empty after a collection, so the heap-after-GC ratio stays meaningful.
The `threads` thresholds are rounded to whole threads.

### `JvmAlertsConfig`

| Field             | Type                    | Default                                               |
|-------------------|-------------------------|-------------------------------------------------------|
| `idPrefix`        | `String`                | `"jvm"`: ids are `<idPrefix>-<alert>`                 |
| `groupBy`         | `List[LabelKey[?]]`     | `List(JvmAttributes.Job, JvmAttributes.Instance)`     |
| `labels`          | `Map[String, String]`   | `Map.empty`: added to every alert, e.g. a routing label |
| `heapAfterGc`     | `Option[AlertSettings]` | `Some(AlertSettings(critical = 0.9, warning = Some(0.8)))` |
| `gcOverhead`      | `Option[AlertSettings]` | `Some(AlertSettings(critical = 0.25, warning = Some(0.1)))` |
| `cpu`             | `Option[AlertSettings]` | `Some(AlertSettings(critical = 0.95, warning = Some(0.8), window = 10.minutes))` |
| `fileDescriptors` | `Option[AlertSettings]` | `None`                                                |
| `threads`         | `Option[AlertSettings]` | `None`                                                |

### `AlertSettings`

| Field        | Type                     | Default             |
|--------------|--------------------------|---------------------|
| `critical`   | `Double`                 | required            |
| `warning`    | `Option[Double]`         | `None`              |
| `window`     | `FiniteDuration`         | `5.minutes`         |
| `pendingFor` | `Option[FiniteDuration]` | `Some(5.minutes)`   |

Presets: `AlertSettings.FileDescriptors` (`critical = 0.9, warning = Some(0.8)`).

`groupBy` takes shared keys, not labels: every key must be declared by the alert's metrics. `from` reports it
otherwise, together with any invalid threshold:

```scala mdoc
JvmAlerts.from(JvmAlertsConfig(groupBy = List(JvmAttributes.MemoryPoolName)))
JvmAlerts.from(JvmAlertsConfig(gcOverhead = Some(AlertSettings(critical = Double.NaN))))
```

## 4. Dashboard

```scala mdoc:silent
import oac4s.blocks.jvm.dashboard.*

val dashboard = JvmDashboard.unsafeFrom(JvmDashboardConfig(
  uid    = "orders-jvm",
  title  = "Orders JVM",
  rows   = JvmRow.Default :+ JvmRow.FileDescriptors,
  alerts = tuned.all     // an Alerts row with each alert's signal and thresholds
))
```

```scala mdoc
dashboard.rows.map(_.title)
dashboard.variables.map(_.name)
```

| Row (`JvmRow.`)   | Title              | Widgets                                                                      |
|-------------------|--------------------|------------------------------------------------------------------------------|
| `Overview`        | Overview           | heap used, live threads, CPU utilization, loaded classes                     |
| `Memory`          | Memory             | heap used/committed/limit, heap after GC fraction, heap and non-heap by pool |
| `Gc`              | Garbage collection | time in GC (fraction, per minute), collections/s, p99 GC duration, heatmap   |
| `Threads`         | Threads            | threads by state, daemon threads                                             |
| `Cpu`             | CPU                | CPU utilization, CPU time (cores busy), available processors                 |
| `Classes`         | Classes            | loaded classes, loaded and unloaded/s                                        |
| `FileDescriptors` | File descriptors   | open file descriptors and limit; not in `JvmRow.Default`                     |

### `JvmDashboardConfig`

| Field       | Type                     | Default                                           |
|-------------|--------------------------|---------------------------------------------------|
| `uid`       | `String`                 | `"jvm"`                                           |
| `title`     | `String`                 | `"JVM"`                                           |
| `tags`      | `List[String]`           | `List("jvm")`                                     |
| `variables` | `List[LabelKey[?]]`      | `List(JvmAttributes.Job, JvmAttributes.Instance)` |
| `rows`      | `List[JvmRow]`           | `JvmRow.Default`: every row but `FileDescriptors` |
| `alerts`    | `List[Alert]`            | `Nil`: no Alerts row                              |
| `timeRange` | `FiniteDuration`         | `6.hours`                                         |
| `refresh`   | `Option[FiniteDuration]` | `Some(1.minute)`                                  |

Rows show in the given order, duplicates dropped. The variables are Grafana `label_values` queries, each narrowed by
the ones before it (`instance` by the selected `job`). Alerts in the Alerts row ignore the variables their metrics
don't declare, so alerts on other metrics render too.

## 5. Testing

The alerts run in the [testkit](/testing/testkit) like any other alert. Record values with the test algebras, advance
the clock and check what fires (after `blocks/jvm-alerts/src/test/scala/oac4s/blocks/jvm/alerts/JvmAlertsSuite.scala`):

```scala mdoc:silent
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import oac4s.alerts.Severity
import oac4s.alerts.testkit.{TestAlertRuntime, TestUpDownCounterAlgebra}
import scala.concurrent.duration.*

val heapOnly = JvmAlerts.unsafeFrom(JvmAlertsConfig(gcOverhead = None, cpu = None))
val app      = List(JvmMemoryUsedAfterLastGc.job := "api", JvmMemoryUsedAfterLastGc.instance := "a")

val scenario: IO[(Set[(String, Severity)], Set[(String, Severity)])] =
  for
    rt    <- TestAlertRuntime.manual[IO](heapOnly.all)
    ud     = TestUpDownCounterAlgebra[IO](rt.recorder)
    used  <- ud.unsafeUpDownCounter(JvmMemoryUsedAfterLastGc)
    limit <- ud.unsafeUpDownCounter(JvmMemoryLimit)
    _     <- ud.add(used, 850L, (JvmMemoryUsedAfterLastGc.memoryType := JvmMemoryType.Heap) :: (JvmMemoryUsedAfterLastGc.memoryPoolName := "G1 Old Gen") :: app*)
    _     <- ud.add(limit, 1000L, JvmMemoryLimit.memoryType := JvmMemoryType.Heap, JvmMemoryLimit.memoryPoolName := "G1 Old Gen", JvmMemoryLimit.job := "api", JvmMemoryLimit.instance := "a")
    _     <- rt.advance(2.minutes)
    early <- rt.firing
    _     <- rt.advance(5.minutes)
    later <- rt.firing
  yield (early, later)
```

```scala mdoc
scenario.unsafeRunSync()
```

85% of the heap in use after GC crosses the 0.8 warning, but only fires once it has held for the 5 minute
`pendingFor`.
