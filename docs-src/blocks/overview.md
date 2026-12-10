# Blocks

Blocks are ready-made metric definitions, alerts and dashboards for well-known instrumentation. You add the
instrumentation to your app, depend on a block, and get alert rules and a Grafana dashboard that match the metric
names and labels it exports.

Every block comes as three separate projects, so you take only what you need: the metrics with your own alerts, the
dashboard without the alerts, or all three.

| Project                     | Directory                      | What                                                                                       |
|-----------------------------|--------------------------------|--------------------------------------------------------------------------------------------|
| `blocksJvmMetrics`          | `blocks/jvm-metrics`           | `JvmMemoryUsed`, `JvmGcDuration`, `JvmThreadCount`, ...: generated from the semconv JVM model |
| `blocksJvmAlerts`           | `blocks/jvm-alerts`            | `JvmAlerts.from(JvmAlertsConfig(...))`                                                     |
| `blocksJvmDashboard`        | `blocks/jvm-dashboard`         | `JvmDashboard.from(JvmDashboardConfig(...))`                                               |
| `blocksKeypoolMetrics`      | `blocks/keypool-metrics`       | `KeypoolResourceCount`, `KeypoolAcquireDuration`, ...: generated from YAML matching keypool-otel4s |
| `blocksKeypoolAlerts`       | `blocks/keypool-alerts`        | `KeypoolAlerts.from(KeypoolAlertsConfig(...))`                                             |
| `blocksKeypoolDashboard`    | `blocks/keypool-dashboard`     | `KeypoolDashboard.from(KeypoolDashboardConfig(...))`                                       |
| `blocksCatsEffectMetrics`   | `blocks/cats-effect-metrics`   | `CatsEffectRuntimeCpuStarvationCount`, ...: generated from YAML matching otel4s `IORuntimeMetrics` |
| `blocksCatsEffectAlerts`    | `blocks/cats-effect-alerts`    | `CatsEffectAlerts.from(CatsEffectAlertsConfig(...))`                                       |
| `blocksCatsEffectDashboard` | `blocks/cats-effect-dashboard` | `CatsEffectDashboard.from(CatsEffectDashboardConfig(...))`                                 |

The alerts and dashboard projects depend on the metrics project of their block, never on each other.

| Block       | Instrumentation                                  | Page                       |
|-------------|--------------------------------------------------|----------------------------|
| JVM         | OpenTelemetry Java runtime-telemetry             | [JVM](/blocks/jvm)         |
| Keypool     | keypool's otel4s module (`Otel4sMetrics`)        | [Keypool](/blocks/keypool) |
| Cats Effect | otel4s `IORuntimeMetrics`                        | [Cats Effect](/blocks/cats-effect) |

The metrics projects are generated from semantic convention YAML by [sbt-oac4s-semconv](/blocks/semconv-plugin).

## Depending on a block

```scala
libraryDependencies ++= Seq(
  "oac4s" %% "blocksjvmmetrics"   % "@VERSION@", // metric definitions only
  "oac4s" %% "blocksjvmalerts"    % "@VERSION@", // alerts, pulls in the metrics
  "oac4s" %% "blocksjvmdashboard" % "@VERSION@"  // dashboard, pulls in the metrics
)
```

The artifact names are the sbt project ids, lowercased: `blockskeypoolmetrics`, `blockskeypoolalerts`,
`blockskeypooldashboard`, `blockscatseffectmetrics`, `blockscatseffectalerts`, `blockscatseffectdashboard`.

The alerts depend only on the backend-neutral `alerts` module and the dashboards only on `dashboards`. To render
them, add a backend such as `alertsgrafana` and `dashboardsgrafana` (see [Grafana alert rules](/backends/grafana-alerts)
and [Grafana dashboards](/dashboards/grafana)).

## Shared conventions

All three blocks follow the same shape:

- `<Block>Alerts.from(config)` returns `Either[String, <Block>Alerts]`, `unsafeFrom(config)` throws
  `IllegalArgumentException` on invalid input. Both default to the config's defaults.
- `<Block>AlertsConfig` has `idPrefix`, `groupBy`, `labels` and one `Option[AlertSettings]` per alert. `None`
  disables an alert. Alerts that are off by default have a preset `AlertSettings` to turn them on with.
- `AlertSettings(critical, warning = None, window = 5.minutes, pendingFor = Some(5.minutes))` holds the thresholds
  in the alert's own scale. Every block package defines its own `AlertSettings`, so import it from the block you
  configure.
- The result has one `Option[Alert]` field per alert, and `all: List[Alert]` with the enabled ones.
- `<Block>Dashboard.from(config)` returns `Either[String, Dashboard]`. `<Block>DashboardConfig` has `uid`, `title`,
  `tags`, `variables`, `rows` (a `<Block>Row` enum), `alerts`, `timeRange` and `refresh`.
- Every generated metric has open `job` and `instance` labels: Prometheus' OTLP translation derives them from
  `service.name` and `service.instance.id`. Alerts group by them by default and the dashboards filter on them.

## Combining with your own alerts

Block alerts are plain `oac4s.alerts.Alert` values, so they go wherever your own alerts go. Concatenate them in one
rule group, or keep them in their own group:

```scala mdoc:silent
import oac4s.alerts.*
import oac4s.blocks.jvm.alerts.{JvmAlerts, JvmAlertsConfig}
import oac4s.blocks.jvm.metrics.*
import oac4s.blocks.keypool.alerts.KeypoolAlerts
import oac4s.filter.*
import scala.concurrent.duration.*

val jvm     = JvmAlerts.unsafeFrom(JvmAlertsConfig(labels = Map("team" -> "platform")))
val keypool = KeypoolAlerts.unsafeFrom()

// Your own alert on a block metric: the generated definitions work like hand-written ones.
val tooManyThreads: Alert.Level =
  Alert.Level.unsafeFrom(
    id = "orders-threads",
    description = "Live platform threads of the orders service",
    signal = Signal.last(JvmThreadCount)(JvmThreadCount.job === "orders"),
    window = 5.minutes,
    critical = 1500L,
    warning = Some(1000L),
    groupBy = List(JvmThreadCount.instance)
  )

val allAlerts: List[Alert] = jvm.all ++ keypool.all :+ tooManyThreads
```

```scala mdoc
allAlerts.map(_.id)
```

Each block exposes its alerts individually too (`jvm.heapAfterGc`, `keypool.pending`, ...), so you can pick a subset
or show one on your own dashboard with `Widget.forAlert`.

The block dashboards take any alerts in `alerts`, not only their own. Each alert becomes a widget in an `Alerts`
row; it ignores the dashboard variables its metrics don't declare, so an alert on another metric still renders.

## Rendering and provisioning

Blocks produce backend-neutral values. The example renders them into Grafana JSON and writes a lock dir, one folder
per block (`example/monitoring/src/main/scala/oac4s/example/monitoring/Generate.scala`):

```scala mdoc:silent
import oac4s.alerts.grafana.GrafanaAlertRenderer
import oac4s.blocks.jvm.dashboard.{JvmDashboard, JvmDashboardConfig}
import oac4s.blocks.keypool.dashboard.{KeypoolDashboard, KeypoolDashboardConfig}
import oac4s.dashboards.grafana.GrafanaDashboardRenderer
import oac4s.grafana.GrafanaDatasource
import oac4s.grafana.provisioner.{Folder, FolderResources, LockDir, Manifest}

val datasource    = GrafanaDatasource.Prometheus("prometheus")
val jvmFolder     = Folder("orders-jvm", "Orders JVM")
val keypoolFolder = Folder("orders-keypool", "Orders keypool")
val dashboards    = GrafanaDashboardRenderer(datasource)
val jvmRules      = GrafanaAlertRenderer.unsafeFrom(datasource, folderUid = jvmFolder.uid, interval = 1.minute)
val keypoolRules  = GrafanaAlertRenderer.unsafeFrom(datasource, folderUid = keypoolFolder.uid, interval = 1.minute)

val manifest: Manifest = Manifest.unsafeFrom(List(
  FolderResources(
    jvmFolder,
    dashboards = List(dashboards.renderJson(JvmDashboard.unsafeFrom(JvmDashboardConfig(alerts = jvm.all :+ tooManyThreads)))),
    ruleGroups = List(jvmRules.renderJson("jvm", jvm.all :+ tooManyThreads))
  ),
  FolderResources(
    keypoolFolder,
    dashboards = List(dashboards.renderJson(KeypoolDashboard.unsafeFrom(KeypoolDashboardConfig(alerts = keypool.all)))),
    ruleGroups = List(keypoolRules.renderJson("keypool", keypool.all))
  )
))
```

```scala mdoc
LockDir.render(manifest).keys.toList.sorted
```

`LockDir.write(dir, manifest)` writes these files, and the provisioner applies them to Grafana: see
[Lock dir and provisioner](/provisioning/lock-dir). To provision with Pulumi instead, see
[Pulumi (Besom)](/provisioning/pulumi).
