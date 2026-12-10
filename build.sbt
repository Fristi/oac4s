ThisBuild / scalaVersion := "3.9.0"
ThisBuild / organization := "oac4s"

val otel4sVersion         = "1.2.0"
val openTelemetryVersion  = "1.68.0" // aligned with otel4s 1.2.0
val runtimeTelemetryVersion = "2.34.0-alpha" // built on opentelemetry 1.68.0
val catsEffectVersion     = "3.7.1"  // keypool-otel4s 0.4.12 needs 3.7
val catsMtlVersion        = "1.6.0"
val squantsVersion        = "1.8.3"
val coulombVersion        = "0.9.1"
val grafanaSdkVersion     = "v0.0.22"
val datadogClientVersion  = "2.62.0"
val http4sVersion         = "0.23.38"
val keypoolVersion        = "0.4.12" // first with the otel4s module
val besomVersion          = "0.5.2"
val besomGrafanaVersion   = "0.19.2-core.0.5" // pulumiverse/grafana provider 0.19.2, built for besom core 0.5
val munitCatsEffect       ="org.typelevel" %% "munit-cats-effect" % "2.1.0" % Test

/** Test dependencies for suites running against grafana/otel-lgtm. */
val grafanaE2ETestDeps = Seq(
  munitCatsEffect,
  "io.circe"           %% "circe-parser"                              % "0.14.14"            % Test,
  "com.dimafeng"       %% "testcontainers-scala-munit"                % "0.44.1"             % Test,
  "org.testcontainers"  % "testcontainers-grafana"                    % "2.0.3"              % Test, // aligned with testcontainers-scala 0.44.1
  "org.typelevel"      %% "otel4s-oteljava"                           % otel4sVersion        % Test,
  "io.opentelemetry"    % "opentelemetry-exporter-otlp"               % openTelemetryVersion % Test,
  "io.opentelemetry"    % "opentelemetry-sdk-extension-autoconfigure" % openTelemetryVersion % Test,
  "org.slf4j"           % "slf4j-simple"                              % "2.0.17"             % Test
)

lazy val root = (project in file("."))
  .aggregate(core, context, catsEffect, catsMtl, otel4s, squants, coulomb, filter, signal, promql, grafana, alerts, alertsTestkit, alertsConformance, alertsGrafana, alertsDatadog, dashboards, dashboardsGrafana, grafanaProvisioner, grafanaBesom, blocksJvmMetrics, blocksJvmAlerts, blocksJvmDashboard, blocksKeypoolMetrics, blocksKeypoolAlerts, blocksKeypoolDashboard, blocksCatsEffectMetrics, blocksCatsEffectAlerts, blocksCatsEffectDashboard, exampleMetrics, exampleServer, exampleMonitoring, examplePulumi)

lazy val core = (project in file("modules/core"))
  .settings(libraryDependencies += "org.scalameta" %% "munit" % "1.1.0" % Test)

lazy val otel4s = (project in file("modules/otel4s"))
  .dependsOn(core)
  .settings(
    libraryDependencies ++= Seq(
      "org.typelevel" %% "otel4s-core-metrics"              % otel4sVersion,
      "org.typelevel" %% "otel4s-oteljava-metrics-testkit"  % otel4sVersion % Test,
      munitCatsEffect
    )
  )

/** Backend-neutral label filter AST, shared by alerts and dashboards. */
lazy val filter = (project in file("modules/filter"))
  .dependsOn(core)
  .settings(libraryDependencies += "org.scalameta" %% "munit" % "1.1.0" % Test)

/** What is measured over a window (counts, ratios, quantiles, ...): the query model shared by alerts and dashboards. */
lazy val signal = (project in file("modules/signal"))
  .dependsOn(core, filter)
  .settings(libraryDependencies += "org.scalameta" %% "munit" % "1.1.0" % Test)

/** Translates filters and signals to PromQL; Prometheus metric naming. */
lazy val promql = (project in file("modules/promql"))
  .dependsOn(filter, signal)
  .settings(libraryDependencies += "org.scalameta" %% "munit" % "1.1.0" % Test)

/** Grafana pieces shared by alerts and dashboards: data sources and UIDs. */
lazy val grafana = (project in file("modules/grafana"))
  .settings(libraryDependencies += "com.grafana" % "grafana-foundation-sdk" % grafanaSdkVersion)

/** Backend-neutral alert model on top of core metric definitions. */
lazy val alerts = (project in file("modules/alerts"))
  .dependsOn(core, filter, signal)
  .settings(libraryDependencies += "org.scalameta" %% "munit" % "1.1.0" % Test)

/** In-memory alert evaluation driven by a manually advanced clock: test alerts without a metrics backend. */
lazy val alertsTestkit = (project in file("modules/alerts-testkit"))
  .dependsOn(alerts)
  .settings(
    libraryDependencies ++= Seq(
      "org.typelevel" %% "cats-effect-kernel" % catsEffectVersion,
      munitCatsEffect
    )
  )

/** Backend-neutral alert conformance scenarios. The testkit is the reference implementation; backends extend
  * `AlertConformanceSuite` in their tests to show they agree with it on the same scenarios.
  */
lazy val alertsConformance = (project in file("modules/alerts-conformance"))
  .dependsOn(alertsTestkit)
  .settings(
    libraryDependencies ++= Seq(
      "org.typelevel" %% "cats-effect"       % catsEffectVersion,
      "org.typelevel" %% "munit-cats-effect" % "2.1.0"
    )
  )

/** Grafana-managed alert rules built with the Grafana Foundation SDK; e2e-tested against grafana/otel-lgtm. */
lazy val alertsGrafana = (project in file("modules/alerts-grafana"))
  .dependsOn(alerts, promql, grafana, otel4s % "test->compile", alertsTestkit % "test->compile", alertsConformance % "test->compile")
  .settings(
    libraryDependencies ++= grafanaE2ETestDeps,
    Test / fork := true
  )

/** Fills shared labels from the ambient scope: `LabelScope` and the `ContextualCounterAlgebra` decorator. */
lazy val context = (project in file("modules/context"))
  .dependsOn(core)
  .settings(libraryDependencies += "org.scalameta" %% "munit" % "1.1.0" % Test)

/** Contextual labels backed by cats-effect's `IOLocal`. */
lazy val catsEffect = (project in file("modules/cats-effect"))
  .dependsOn(context, alertsTestkit % "test->compile", otel4s % "test->compile")
  .settings(
    libraryDependencies ++= Seq(
      "org.typelevel" %% "cats-effect"                     % catsEffectVersion,
      "org.typelevel" %% "otel4s-oteljava-metrics-testkit" % otel4sVersion % Test,
      munitCatsEffect
    )
  )

/** Contextual labels backed by a cats-mtl `Local`, for tagless-final stacks. */
lazy val catsMtl = (project in file("modules/cats-mtl"))
  .dependsOn(context, alertsTestkit % "test->compile")
  .settings(
    libraryDependencies ++= Seq(
      "org.typelevel" %% "cats-mtl" % catsMtlVersion,
      munitCatsEffect
    )
  )

/** Typed counter values from squants, for any unit of measure, mapped onto `Long` / `Double`. */
lazy val squants = (project in file("modules/squants"))
  .dependsOn(core, otel4s % "test->compile")
  .settings(
    libraryDependencies ++= Seq(
      "org.typelevel" %% "squants"                         % squantsVersion,
      "org.typelevel" %% "otel4s-oteljava-metrics-testkit" % otel4sVersion % Test,
      munitCatsEffect
    )
  )

/** Typed counter values from coulomb (`Quantity[V, U]`), for any unit; converts between compatible units on `add`. */
lazy val coulomb = (project in file("modules/coulomb"))
  .dependsOn(core, otel4s % "test->compile")
  .settings(
    libraryDependencies ++= Seq(
      "com.manyangled" %% "coulomb-core"                    % coulombVersion,
      "com.manyangled" %% "coulomb-units"                   % coulombVersion,
      "org.typelevel"  %% "otel4s-oteljava-metrics-testkit" % otel4sVersion % Test,
      munitCatsEffect
    )
  )

/** Datadog monitors rendered with the official datadog-api-client models. */
lazy val alertsDatadog = (project in file("modules/alerts-datadog"))
  .dependsOn(alerts, alertsConformance % "test->compile")
  .settings(
    libraryDependencies ++= Seq(
      "com.datadoghq"  % "datadog-api-client" % datadogClientVersion,
      "io.circe"      %% "circe-parser"       % "0.14.14" % Test,
      munitCatsEffect
    )
  )

/** Backend-neutral dashboard model: variables from shared label keys, widgets over signals. */
lazy val dashboards = (project in file("modules/dashboards"))
  .dependsOn(signal, alerts, squants % "test->compile", coulomb % "test->compile")
  .settings(libraryDependencies += "org.scalameta" %% "munit" % "1.1.0" % Test)

/** Grafana dashboards built with the Grafana Foundation SDK; e2e-tested against grafana/otel-lgtm. */
lazy val dashboardsGrafana = (project in file("modules/dashboards-grafana"))
  .dependsOn(dashboards % "compile->compile;test->test", promql, grafana, otel4s % "test->compile")
  .settings(
    libraryDependencies ++= grafanaE2ETestDeps,
    Test / fork := true
  )

/** Reconciles a committed lock dir of dashboards and alert rule groups with a live Grafana over its HTTP API. */
lazy val grafanaProvisioner = (project in file("modules/grafana-provisioner"))
  .dependsOn(grafana, alertsGrafana % "test->test", dashboardsGrafana % "test->test")
  .settings(
    libraryDependencies ++= grafanaE2ETestDeps,
    Test / fork := true,
    run / fork := true,
    run / baseDirectory := (ThisBuild / baseDirectory).value
  )

/** Provisions folders, dashboards and alert rule groups with Pulumi through Besom: ownership from Pulumi state. */
lazy val grafanaBesom = (project in file("modules/grafana-besom"))
  .dependsOn(grafana, alertsGrafana % "compile->compile;test->test", dashboardsGrafana)
  .settings(
    libraryDependencies ++= Seq(
      "org.virtuslab" %% "besom-core"    % besomVersion,
      "org.virtuslab" %% "besom-grafana" % besomGrafanaVersion,
      "org.scalameta" %% "munit"         % "1.1.0"   % Test,
      "io.circe"      %% "circe-parser"  % "0.14.14" % Test
    )
  )

// ---------------------------------------------------------------------------------------------------------------
// Runnable example, see example/README.md

val exampleSettings = Seq(publish / skip := true)

/** Metric definitions shared by the example server (emits) and monitoring (alerts, dashboards). */
lazy val exampleMetrics = (project in file("example/metrics"))
  .dependsOn(core, squants)
  .settings(exampleSettings)

/** http4s server emitting the example metrics over OTLP, plus JVM and Cats Effect runtime metrics; calls open-meteo
  * through a keypool of ember clients.
  */
lazy val exampleServer = (project in file("example/server"))
  .dependsOn(exampleMetrics, otel4s)
  .settings(
    exampleSettings,
    libraryDependencies ++= Seq(
      "org.http4s"       %% "http4s-ember-server"                       % http4sVersion,
      "org.http4s"       %% "http4s-dsl"                                % http4sVersion,
      "org.http4s"       %% "http4s-ember-client"                       % http4sVersion,
      "org.http4s"       %% "http4s-circe"                              % http4sVersion,
      "io.circe"         %% "circe-generic"                             % "0.14.14",
      "org.typelevel"    %% "keypool-otel4s"                            % keypoolVersion,
      "org.typelevel"    %% "otel4s-oteljava"                           % otel4sVersion,
      "org.typelevel"    %% "otel4s-instrumentation-metrics"            % otel4sVersion,
      "io.opentelemetry.instrumentation" % "opentelemetry-runtime-telemetry" % runtimeTelemetryVersion,
      "io.opentelemetry"  % "opentelemetry-exporter-otlp"               % openTelemetryVersion,
      "io.opentelemetry"  % "opentelemetry-sdk-extension-autoconfigure" % openTelemetryVersion,
      "org.slf4j"         % "slf4j-simple"                              % "2.0.17"
    ),
    run / fork := true,
    run / envVars ++= Map(
      "OTEL_SERVICE_NAME"           -> "example-server",
      "OTEL_EXPORTER_OTLP_ENDPOINT" -> "http://localhost:4318",
      "OTEL_EXPORTER_OTLP_PROTOCOL" -> "http/protobuf",
      "OTEL_METRIC_EXPORT_INTERVAL" -> "5000",
      "OTEL_TRACES_EXPORTER"        -> "none",
      "OTEL_LOGS_EXPORTER"          -> "none"
    )
  )

/** Alerts and dashboards over the example metrics, generated into the committed lock dir. */
lazy val exampleMonitoring = (project in file("example/monitoring"))
  .dependsOn(exampleMetrics, blocksJvmAlerts, blocksJvmDashboard, blocksKeypoolAlerts, blocksKeypoolDashboard, blocksCatsEffectAlerts, blocksCatsEffectDashboard, alertsGrafana, dashboardsGrafana, grafanaProvisioner)
  .settings(
    exampleSettings,
    libraryDependencies += munitCatsEffect,
    run / fork := true,
    run / baseDirectory := (ThisBuild / baseDirectory).value,
    Test / fork := true,
    Test / baseDirectory := (ThisBuild / baseDirectory).value,
    // On the test classpath so editing the lock dir re-runs the golden test under sbt 2's incremental `test`.
    Test / unmanagedResourceDirectories += (ThisBuild / baseDirectory).value / "example/grafana/generated"
  )

/** Pulumi program provisioning the example's folders, dashboards and alerts, see example/pulumi/README.md. */
lazy val examplePulumi = (project in file("example/pulumi"))
  .dependsOn(exampleMonitoring, grafanaBesom)
  .settings(
    exampleSettings,
    libraryDependencies += "org.scalameta" %% "munit" % "1.1.0" % Test,
    // Forked so the Pulumi engine's env vars (set on sbt by Besom's language host) reach the program.
    run / fork := true
  )

/** Local lgtm from example/docker-compose.yml; its admin credentials are pinned there. */
val localGrafana = "--dir example/grafana/generated --url http://localhost:3000 --user admin --password admin"

addCommandAlias("grafanaGenerate", "exampleMonitoring/run")
addCommandAlias("grafanaPlan", s"grafanaProvisioner/run $localGrafana --dry-run")
addCommandAlias("grafanaApply", s"grafanaProvisioner/run $localGrafana")

// ---------------------------------------------------------------------------------------------------------------
// Blocks: ready-made metric definitions, alerts and dashboards for well-known instrumentation, see blocks/README.md

/** JVM runtime metric definitions, generated from the vendored OpenTelemetry semconv YAML (blocks/jvm-metrics/semconv). */
lazy val blocksJvmMetrics = (project in file("blocks/jvm-metrics"))
  .enablePlugins(oac4s.semconv.Oac4sSemconvPlugin)
  .dependsOn(core)
  .settings(
    libraryDependencies += "org.scalameta" %% "munit" % "1.1.0" % Test,
    semconvSources              := Seq("metrics.yaml", "registry.yaml").map(baseDirectory.value / "semconv" / _),
    semconvPackage              := "oac4s.blocks.jvm.metrics",
    semconvPrefix               := "Jvm",
    semconvStripAttributePrefix := "jvm.",
    // Bucket advice of the OpenTelemetry Java runtime-telemetry instrumentation, which records jvm.gc.duration.
    semconvHistogramBuckets     := Map("jvm.gc.duration" -> Seq(0.01, 0.1, 1, 10)),
    // Prometheus' OTLP translation turns service.name (and namespace) into `job`, service.instance.id into `instance`.
    semconvExtraLabels          := Seq("job", "instance")
  )

/** Alerts on the JVM metrics (heap after GC, GC overhead, CPU, file descriptors, threads), configurable with sane defaults. */
lazy val blocksJvmAlerts = (project in file("blocks/jvm-alerts"))
  .dependsOn(blocksJvmMetrics, alerts, alertsTestkit % Test)
  .settings(libraryDependencies += munitCatsEffect)

/** A dashboard over the JVM metrics, configurable with sane defaults; optionally shows any alerts. */
lazy val blocksJvmDashboard = (project in file("blocks/jvm-dashboard"))
  .dependsOn(blocksJvmMetrics, dashboards, dashboardsGrafana % Test)
  .settings(libraryDependencies ++= Seq("org.scalameta" %% "munit" % "1.1.0" % Test, "io.circe" %% "circe-parser" % "0.14.14" % Test))

/** Connection pool metric definitions matching keypool's otel4s module (`Otel4sMetrics`), generated from the
  * semconv-style YAML in blocks/keypool-metrics/semconv (keypool publishes no semconv model of its own).
  */
lazy val blocksKeypoolMetrics = (project in file("blocks/keypool-metrics"))
  .enablePlugins(oac4s.semconv.Oac4sSemconvPlugin)
  .dependsOn(core)
  .settings(
    libraryDependencies += "org.scalameta" %% "munit" % "1.1.0" % Test,
    semconvSources              := Seq("metrics.yaml", "registry.yaml").map(baseDirectory.value / "semconv" / _),
    semconvPackage              := "oac4s.blocks.keypool.metrics",
    semconvPrefix               := "Keypool",
    semconvStripAttributePrefix := "keypool.",
    // Otel4sMetrics.Config.Defaults.histogramBucketBoundaries, used by all three duration histograms.
    semconvHistogramBuckets     := {
      val buckets = Seq(0.005, 0.01, 0.025, 0.05, 0.075, 0.1, 0.25, 0.5, 0.75, 1, 2.5, 5, 7.5, 10)
      Seq("keypool.acquire.duration", "keypool.resource.use.duration", "keypool.resource.create.duration")
        .map(_ -> buckets).toMap
    },
    semconvExtraLabels          := Seq("job", "instance")
  )

/** Alerts on the keypool metrics (acquire latency, pending acquires, create latency, unreusable resources). */
lazy val blocksKeypoolAlerts = (project in file("blocks/keypool-alerts"))
  .dependsOn(blocksKeypoolMetrics, alerts, alertsTestkit % Test)
  .settings(libraryDependencies += munitCatsEffect)

/** A dashboard over the keypool metrics, configurable with sane defaults; optionally shows any alerts. */
lazy val blocksKeypoolDashboard = (project in file("blocks/keypool-dashboard"))
  .dependsOn(blocksKeypoolMetrics, dashboards, dashboardsGrafana % Test)
  .settings(libraryDependencies ++= Seq("org.scalameta" %% "munit" % "1.1.0" % Test, "io.circe" %% "circe-parser" % "0.14.14" % Test))

/** Cats Effect IO runtime metric definitions matching otel4s' `IORuntimeMetrics` (otel4s-instrumentation-metrics),
  * generated from the semconv-style YAML in blocks/cats-effect-metrics/semconv (otel4s publishes no semconv model).
  */
lazy val blocksCatsEffectMetrics = (project in file("blocks/cats-effect-metrics"))
  .enablePlugins(oac4s.semconv.Oac4sSemconvPlugin)
  .dependsOn(core)
  .settings(
    libraryDependencies += "org.scalameta" %% "munit" % "1.1.0" % Test,
    semconvSources     := Seq("metrics.yaml", "registry.yaml").map(baseDirectory.value / "semconv" / _),
    semconvPackage     := "oac4s.blocks.catseffect.metrics",
    semconvPrefix      := "CatsEffect",
    semconvExtraLabels := Seq("job", "instance")
  )

/** Alerts on the Cats Effect runtime metrics (CPU starvation, clock drift, blocked threads, suspended fibers). */
lazy val blocksCatsEffectAlerts = (project in file("blocks/cats-effect-alerts"))
  .dependsOn(blocksCatsEffectMetrics, alerts, alertsTestkit % Test)
  .settings(libraryDependencies += munitCatsEffect)

/** A dashboard over the Cats Effect runtime metrics, configurable with sane defaults; optionally shows any alerts. */
lazy val blocksCatsEffectDashboard = (project in file("blocks/cats-effect-dashboard"))
  .dependsOn(blocksCatsEffectMetrics, dashboards, dashboardsGrafana % Test)
  .settings(libraryDependencies ++= Seq("org.scalameta" %% "munit" % "1.1.0" % Test, "io.circe" %% "circe-parser" % "0.14.14" % Test))

// ---------------------------------------------------------------------------------------------------------------
// Documentation site: mdoc compiles docs-src/ into docs/, VitePress builds docs/ (`npm run docs:build`)

lazy val docs = (project in file("docs"))
  .enablePlugins(MdocPlugin)
  .dependsOn(core, context, catsEffect, catsMtl, otel4s, squants, coulomb, filter, signal, promql, grafana, alerts, alertsTestkit, alertsConformance, alertsGrafana, alertsDatadog, dashboards, dashboardsGrafana, grafanaProvisioner, blocksJvmMetrics, blocksJvmAlerts, blocksJvmDashboard, blocksKeypoolMetrics, blocksKeypoolAlerts, blocksKeypoolDashboard, blocksCatsEffectMetrics, blocksCatsEffectAlerts, blocksCatsEffectDashboard, exampleMetrics, exampleMonitoring)
  .settings(
    publish / skip := true,
    mdocIn         := (ThisBuild / baseDirectory).value / "docs-src",
    mdocOut        := baseDirectory.value,
    mdocVariables  := Map("VERSION" -> version.value),
    // VitePress resolves absolute links like /alerts/signals, mdoc's link checker doesn't.
    mdocExtraArguments := Seq("--no-link-hygiene")
  )
