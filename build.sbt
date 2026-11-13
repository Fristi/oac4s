ThisBuild / scalaVersion := "3.9.0"
ThisBuild / organization := "oac4s"

val otel4sVersion         = "1.1.0"
val openTelemetryVersion  = "1.64.0" // aligned with otel4s 1.1.0
val catsEffectVersion     = "3.6.3"
val catsMtlVersion        = "1.6.0"
val squantsVersion        = "1.8.3"
val coulombVersion        = "0.9.1"
val grafanaSdkVersion     = "v0.0.22"
val datadogClientVersion  = "2.62.0"
val munitCatsEffect       = "org.typelevel" %% "munit-cats-effect" % "2.1.0" % Test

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
  .aggregate(core, context, catsEffect, catsMtl, otel4s, squants, coulomb, filter, signal, promql, grafana, alerts, alertsTestkit, alertsGrafana, alertsDatadog, dashboards, dashboardsGrafana)

lazy val core = project
  .settings(libraryDependencies += "org.scalameta" %% "munit" % "1.1.0" % Test)

lazy val otel4s = project
  .dependsOn(core)
  .settings(
    libraryDependencies ++= Seq(
      "org.typelevel" %% "otel4s-core-metrics"              % otel4sVersion,
      "org.typelevel" %% "otel4s-oteljava-metrics-testkit"  % otel4sVersion % Test,
      munitCatsEffect
    )
  )

/** Backend-neutral label filter AST, shared by alerts and dashboards. */
lazy val filter = project
  .dependsOn(core)
  .settings(libraryDependencies += "org.scalameta" %% "munit" % "1.1.0" % Test)

/** What is measured over a window (counts, ratios, quantiles, ...): the query model shared by alerts and dashboards. */
lazy val signal = project
  .dependsOn(core, filter)
  .settings(libraryDependencies += "org.scalameta" %% "munit" % "1.1.0" % Test)

/** Translates filters and signals to PromQL; Prometheus metric naming. */
lazy val promql = project
  .dependsOn(filter, signal)
  .settings(libraryDependencies += "org.scalameta" %% "munit" % "1.1.0" % Test)

/** Grafana pieces shared by alerts and dashboards: data sources and UIDs. */
lazy val grafana = project
  .settings(libraryDependencies += "com.grafana" % "grafana-foundation-sdk" % grafanaSdkVersion)

/** Backend-neutral alert model on top of core metric definitions. */
lazy val alerts = project
  .dependsOn(core, filter, signal)
  .settings(libraryDependencies += "org.scalameta" %% "munit" % "1.1.0" % Test)

/** In-memory alert evaluation driven by a manually advanced clock: test alerts without a metrics backend. */
lazy val alertsTestkit = (project in file("alerts-testkit"))
  .dependsOn(alerts)
  .settings(
    libraryDependencies ++= Seq(
      "org.typelevel" %% "cats-effect-kernel" % catsEffectVersion,
      munitCatsEffect
    )
  )

/** Grafana-managed alert rules built with the Grafana Foundation SDK; e2e-tested against grafana/otel-lgtm. */
lazy val alertsGrafana = (project in file("alerts-grafana"))
  .dependsOn(alerts, promql, grafana, otel4s % "test->compile", alertsTestkit % "test->compile")
  .settings(
    libraryDependencies ++= grafanaE2ETestDeps,
    Test / fork := true
  )

/** Fills shared labels from the ambient scope: `LabelScope` and the `ContextualCounterAlgebra` decorator. */
lazy val context = project
  .dependsOn(core)
  .settings(libraryDependencies += "org.scalameta" %% "munit" % "1.1.0" % Test)

/** Contextual labels backed by cats-effect's `IOLocal`. */
lazy val catsEffect = (project in file("cats-effect"))
  .dependsOn(context, alertsTestkit % "test->compile", otel4s % "test->compile")
  .settings(
    libraryDependencies ++= Seq(
      "org.typelevel" %% "cats-effect"                     % catsEffectVersion,
      "org.typelevel" %% "otel4s-oteljava-metrics-testkit" % otel4sVersion % Test,
      munitCatsEffect
    )
  )

/** Contextual labels backed by a cats-mtl `Local`, for tagless-final stacks. */
lazy val catsMtl = (project in file("cats-mtl"))
  .dependsOn(context, alertsTestkit % "test->compile")
  .settings(
    libraryDependencies ++= Seq(
      "org.typelevel" %% "cats-mtl" % catsMtlVersion,
      munitCatsEffect
    )
  )

/** Typed counter values from squants, for any unit of measure, mapped onto `Long` / `Double`. */
lazy val squants = project
  .dependsOn(core, otel4s % "test->compile")
  .settings(
    libraryDependencies ++= Seq(
      "org.typelevel" %% "squants"                         % squantsVersion,
      "org.typelevel" %% "otel4s-oteljava-metrics-testkit" % otel4sVersion % Test,
      munitCatsEffect
    )
  )

/** Typed counter values from coulomb (`Quantity[V, U]`), for any unit; converts between compatible units on `add`. */
lazy val coulomb = project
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
lazy val alertsDatadog = (project in file("alerts-datadog"))
  .dependsOn(alerts)
  .settings(
    libraryDependencies ++= Seq(
      "com.datadoghq"  % "datadog-api-client" % datadogClientVersion,
      "io.circe"      %% "circe-parser"       % "0.14.14" % Test,
      munitCatsEffect
    )
  )

/** Backend-neutral dashboard model: variables from shared label keys, widgets over signals. */
lazy val dashboards = project
  .dependsOn(signal, alerts, squants % "test->compile", coulomb % "test->compile")
  .settings(libraryDependencies += "org.scalameta" %% "munit" % "1.1.0" % Test)

/** Grafana dashboards built with the Grafana Foundation SDK; e2e-tested against grafana/otel-lgtm. */
lazy val dashboardsGrafana = (project in file("dashboards-grafana"))
  .dependsOn(dashboards % "compile->compile;test->test", promql, grafana, otel4s % "test->compile")
  .settings(
    libraryDependencies ++= grafanaE2ETestDeps,
    Test / fork := true
  )
