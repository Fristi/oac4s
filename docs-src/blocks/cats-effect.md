# Cats Effect

The Cats Effect block covers the IO runtime metrics of otel4s'
[`IORuntimeMetrics`](https://typelevel.org/otel4s/instrumentation/metrics-cats-effect-io-runtime.html)
(`otel4s-instrumentation-metrics` 1.2.0) with `IORuntimeMetrics.Config.default`: CPU starvation and the
work-stealing thread pool.

```scala
libraryDependencies ++= Seq(
  "oac4s" %% "blockscatseffectmetrics"   % "@VERSION@",
  "oac4s" %% "blockscatseffectalerts"    % "@VERSION@",
  "oac4s" %% "blockscatseffectdashboard" % "@VERSION@"
)
```

## 1. Instrument your app

Register the metrics of the `IOApp`'s runtime for the app's lifetime. From
`example/server/src/main/scala/oac4s/example/server/Main.scala`:

```scala
// "org.typelevel" %% "otel4s-instrumentation-metrics" % "1.2.0"
import org.typelevel.otel4s.instrumentation.ce.IORuntimeMetrics
import org.typelevel.otel4s.oteljava.OtelJava

object Main extends IOApp.Simple:
  def run: IO[Unit] =
    OtelJava.autoConfigured[IO]()
      .flatTap(otel => IORuntimeMetrics.register[IO](runtime.metrics, IORuntimeMetrics.Config.default)(using summon, otel.meterProvider))
      .use(otel => ...)
```

The work-stealing pool metrics exist on the JVM and Scala Native only.

## 2. The metrics

otel4s publishes no semantic convention model, so `blocks/cats-effect-metrics/semconv/` holds hand-written YAML,
like keypool's. All metric names start with `cats.effect.runtime.` and all objects with `CatsEffectRuntime`.
Everything lives in `oac4s.blocks.catseffect.metrics`; all values are `Long`.

| Metric (`cats.effect.runtime.` + ...)            | Object (`CatsEffectRuntime` + ...)          | Instrument      | Unit          | Labels |
|--------------------------------------------------|---------------------------------------------|-----------------|---------------|--------|
| `cpu.starvation.count`                           | `CpuStarvationCount`                        | counter         |               |        |
| `cpu.starvation.clock.drift.current`             | `CpuStarvationClockDriftCurrent`            | gauge           | `ms`          |        |
| `cpu.starvation.clock.drift.max`                 | `CpuStarvationClockDriftMax`                | gauge           | `ms`          |        |
| `wstp.compute.thread.count`                      | `WstpComputeThreadCount`                    | gauge           | `{thread}`    | P      |
| `wstp.compute.thread.active.count`               | `WstpComputeThreadActiveCount`              | gauge           | `{thread}`    | P      |
| `wstp.compute.thread.searching.count`            | `WstpComputeThreadSearchingCount`           | gauge           | `{thread}`    | P      |
| `wstp.compute.thread.blocked.count`              | `WstpComputeThreadBlockedCount`             | gauge           | `{thread}`    | P      |
| `wstp.compute.fiber.enqueued.count`              | `WstpComputeFiberEnqueuedCount`             | gauge           | `{fiber}`     | P      |
| `wstp.compute.fiber.suspended.count`             | `WstpComputeFiberSuspendedCount`            | gauge           | `{fiber}`     | P      |
| `wstp.worker.thread.idle.duration`               | `WstpWorkerThreadIdleDuration`              | counter         | `ns`          | P, W   |
| `wstp.worker.thread.event.count`                 | `WstpWorkerThreadEventCount`                | counter         | `{event}`     | P, W, `threadEvent` |
| `wstp.worker.localqueue.fiber.enqueued.count`    | `WstpWorkerLocalqueueFiberEnqueuedCount`    | up-down counter | `{fiber}`     | P, W   |
| `wstp.worker.localqueue.fiber.count`             | `WstpWorkerLocalqueueFiberCount`            | counter         | `{fiber}`     | P, W   |
| `wstp.worker.localqueue.fiber.spillover.count`   | `WstpWorkerLocalqueueFiberSpilloverCount`   | counter         | `{fiber}`     | P, W   |
| `wstp.worker.localqueue.fiber.steal_attempt.count` | `WstpWorkerLocalqueueFiberStealAttemptCount` | counter      | `{fiber}`     | P, W   |
| `wstp.worker.localqueue.fiber.stolen.count`      | `WstpWorkerLocalqueueFiberStolenCount`      | counter         | `{fiber}`     | P, W   |
| `wstp.worker.timerheap.outstanding.count`        | `WstpWorkerTimerheapOutstandingCount`       | up-down counter | `{timer}`     | P, W   |
| `wstp.worker.timerheap.timer.count`              | `WstpWorkerTimerheapTimerCount`             | counter         | `{timer}`     | P, W, `timerState` |
| `wstp.worker.timerheap.packed.count`             | `WstpWorkerTimerheapPackedCount`            | counter         | `{event}`     | P, W   |
| `wstp.worker.timerheap.next.due`                 | `WstpWorkerTimerheapNextDue`                | gauge           | `ns`          | P, W   |
| `wstp.worker.poller.operation.outstanding.count` | `WstpWorkerPollerOperationOutstandingCount` | up-down counter | `{operation}` | P, W, `pollerOperation` |
| `wstp.worker.poller.operation.count`             | `WstpWorkerPollerOperationCount`            | counter         | `{operation}` | P, W, `pollerOperation`, `pollerOperationStatus` |

P is `poolId`, W is `workerIndex`. Every metric also has `job` and `instance` labels. The CPU starvation metrics have
no `pool.id`.

| Key (`CatsEffectAttributes.`) | Label key                 | Type                                                                |
|-------------------------------|---------------------------|---------------------------------------------------------------------|
| `PoolId`                      | `pool.id`                 | `String`                                                            |
| `WorkerIndex`                 | `worker.index`            | `String` (an int in otel4s: the generator turns no int attribute into a label) |
| `ThreadEvent`                 | `thread.event`            | `ThreadEvent`: `Parked`, `Polled`, `Blocked`, `Respawn`             |
| `TimerState`                  | `timer.state`             | `TimerState`: `Executed`, `Scheduled`, `Canceled`                   |
| `PollerOperation`             | `poller.operation`        | `PollerOperation`: `Accept`, `Connect`, `Read`, `Write`             |
| `PollerOperationStatus`       | `poller.operation.status` | `PollerOperationStatus`: `Submitted`, `Succeeded`, `Errored`, `Canceled` |
| `Job`                         | `job`                     | `String`                                                            |
| `Instance`                    | `instance`                | `String`                                                            |

The enums have no `CatsEffect` prefix: the generator names enums after the attribute id, and these ids don't start
with the block's name.

```scala mdoc
import oac4s.blocks.catseffect.metrics.*

CatsEffectMetrics.all.size
CatsEffectRuntimeWstpWorkerThreadEventCount.labels.map(_.key)
```

## 3. Alerts

```scala mdoc:silent
import oac4s.blocks.catseffect.alerts.*

val defaults = CatsEffectAlerts.unsafeFrom()
val tuned = CatsEffectAlerts.unsafeFrom(CatsEffectAlertsConfig(
  clockDrift      = Some(AlertSettings(critical = 500, warning = Some(50))),
  blockedThreads  = Some(AlertSettings.BlockedThreads),    // enabled with the preset
  suspendedFibers = Some(AlertSettings.SuspendedFibers)    // enabled with the preset
))
```

```scala mdoc
defaults.all.map(_.id)
tuned.all.map(_.id)
```

| Alert                          | Field             | Signal                                                  | Kind    | Default                          |
|--------------------------------|-------------------|---------------------------------------------------------|---------|----------------------------------|
| `cats-effect-cpu-starvation`   | `cpuStarvation`   | `cpu.starvation.count` events in the window             | `Count` | warn 1, crit 10, 10m, no pending |
| `cats-effect-clock-drift`      | `clockDrift`      | max `cpu.starvation.clock.drift.current` in the window, ms | `Level` | warn 100, crit 1000, 5m       |
| `cats-effect-blocked-threads`  | `blockedThreads`  | average `wstp.compute.thread.blocked.count`             | `Level` | off (`AlertSettings.BlockedThreads`: warn 10, crit 50) |
| `cats-effect-suspended-fibers` | `suspendedFibers` | average `wstp.compute.fiber.suspended.count`            | `Level` | off (`AlertSettings.SuspendedFibers`: warn 10000, crit 100000) |

CPU starvation fires right away: the starvation checker running late is the problem itself. 100 ms is Cats Effect's
default starvation threshold, hence the clock drift warning. `Level` thresholds are rounded to whole numbers.
Blocked threads and suspended fibers are off by default, as `IO.blocking` use and the normal number of suspended
fibers are application specific.

### `CatsEffectAlertsConfig`

| Field             | Type                    | Default                                                                                   |
|-------------------|-------------------------|-------------------------------------------------------------------------------------------|
| `idPrefix`        | `String`                | `"cats-effect"`: ids are `<idPrefix>-<alert>`                                             |
| `groupBy`         | `List[LabelKey[?]]`     | `List(CatsEffectAttributes.Job, CatsEffectAttributes.Instance)`                           |
| `labels`          | `Map[String, String]`   | `Map.empty`                                                                               |
| `cpuStarvation`   | `Option[AlertSettings]` | `Some(AlertSettings(critical = 10, warning = Some(1), window = 10.minutes, pendingFor = None))` |
| `clockDrift`      | `Option[AlertSettings]` | `Some(AlertSettings(critical = 1000, warning = Some(100)))`                               |
| `blockedThreads`  | `Option[AlertSettings]` | `None`                                                                                    |
| `suspendedFibers` | `Option[AlertSettings]` | `None`                                                                                    |

### `AlertSettings`

| Field        | Type                     | Default           |
|--------------|--------------------------|-------------------|
| `critical`   | `Double`                 | required          |
| `warning`    | `Option[Double]`         | `None`            |
| `window`     | `FiniteDuration`         | `5.minutes`       |
| `pendingFor` | `Option[FiniteDuration]` | `Some(5.minutes)` |

Presets: `AlertSettings.BlockedThreads` (`critical = 50, warning = Some(10)`) and `AlertSettings.SuspendedFibers`
(`critical = 100000, warning = Some(10000)`).

`pool.id` can't be a `groupBy` key while the CPU starvation alerts are on, since their metrics don't declare it:

```scala mdoc
CatsEffectAlerts.from(CatsEffectAlertsConfig(groupBy = List(CatsEffectAttributes.PoolId)))
```

To group the pool alerts by pool, build them separately with only those enabled:

```scala mdoc:silent
val perPool = CatsEffectAlerts.unsafeFrom(CatsEffectAlertsConfig(
  idPrefix        = "cats-effect-pool",
  groupBy         = List(CatsEffectAttributes.Job, CatsEffectAttributes.Instance, CatsEffectAttributes.PoolId),
  cpuStarvation   = None,
  clockDrift      = None,
  blockedThreads  = Some(AlertSettings.BlockedThreads)
))
```

```scala mdoc
perPool.all.map(a => a.id -> a.groupKeys)
```

## 4. Dashboard

```scala mdoc:silent
import oac4s.blocks.catseffect.dashboard.*

val dashboard = CatsEffectDashboard.unsafeFrom(CatsEffectDashboardConfig(
  variables = List(CatsEffectAttributes.Job, CatsEffectAttributes.Instance, CatsEffectAttributes.PoolId, CatsEffectAttributes.WorkerIndex),
  alerts    = defaults.all
))
```

```scala mdoc
dashboard.rows.map(_.title)
dashboard.variables.map(_.name)
```

The rows follow Grafana dashboard [21487](https://grafana.com/grafana/dashboards/21487):

| Row (`CatsEffectRow.`) | Title          | Widgets                                                                    |
|------------------------|----------------|----------------------------------------------------------------------------|
| `Overview`             | Overview       | clock drift, CPU starvations, worker, active and blocked threads, suspended fibers |
| `CpuStarvation`        | CPU starvation | CPU starvations, clock drift                                               |
| `Compute`              | Compute pool   | threads, fibers (enqueued and suspended)                                   |
| `WorkerThreads`        | Worker threads | events/s, idle time                                                        |
| `LocalQueues`          | Local queues   | enqueued fibers, fibers enqueued/s, stolen/s, successful steal attempts/s, spilled over/s |
| `TimerHeaps`           | Timer heaps    | next timer due, outstanding timers, timers/s by state, heap packs/s        |
| `Pollers`              | Pollers        | outstanding operations, operations/s                                       |

### `CatsEffectDashboardConfig`

| Field       | Type                     | Default                                                                                       |
|-------------|--------------------------|-----------------------------------------------------------------------------------------------|
| `uid`       | `String`                 | `"cats-effect"`                                                                               |
| `title`     | `String`                 | `"Cats Effect runtime"`                                                                       |
| `tags`      | `List[String]`           | `List("cats-effect")`                                                                         |
| `variables` | `List[LabelKey[?]]`      | `List(CatsEffectAttributes.Job, CatsEffectAttributes.Instance, CatsEffectAttributes.PoolId)` |
| `rows`      | `List[CatsEffectRow]`    | `CatsEffectRow.Default`: all rows                                                             |
| `alerts`    | `List[Alert]`            | `Nil`                                                                                         |
| `timeRange` | `FiniteDuration`         | `6.hours`                                                                                     |
| `refresh`   | `Option[FiniteDuration]` | `Some(1.minute)`                                                                              |

Every widget, the alert widgets included, ignores the variables its metrics don't declare: the CPU starvation
widgets ignore `pool_id`, and only the per worker widgets follow `worker_index`. A variable no Cats Effect metric
declares is an error:

```scala mdoc
val Foreign: oac4s.LabelKey[String] = oac4s.LabelKey("foreign")
CatsEffectDashboard.from(CatsEffectDashboardConfig(variables = List(Foreign)))
```

## 5. Testing

After `blocks/cats-effect-alerts/src/test/scala/oac4s/blocks/catseffect/alerts/CatsEffectAlertsSuite.scala`: one
starvation is tolerated, the third in the window crosses the warning, with no pending period.

```scala mdoc:silent
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import oac4s.alerts.testkit.{TestAlertRuntime, TestCounterAlgebra}
import scala.concurrent.duration.*

val starvationOnly = CatsEffectAlerts.unsafeFrom(CatsEffectAlertsConfig(clockDrift = None))
val app = List(CatsEffectRuntimeCpuStarvationCount.job := "api", CatsEffectRuntimeCpuStarvationCount.instance := "a")

val scenario =
  for
    rt    <- TestAlertRuntime.manual[IO](starvationOnly.all)
    ca     = TestCounterAlgebra[IO](rt.recorder)
    c     <- ca.unsafeCounter(CatsEffectRuntimeCpuStarvationCount)
    _     <- rt.advance(1.minute)
    _     <- ca.add(c, 1L, app*)
    _     <- rt.advance(1.minute)
    once  <- rt.firing
    _     <- ca.add(c, 2L, app*)
    _     <- rt.advance(1.minute)
    fired <- rt.firing
  yield (once, fired)
```

```scala mdoc
scenario.unsafeRunSync()
```
