ThisBuild / scalaVersion := "3.9.0"
ThisBuild / organization := "oac4s"

val otel4sVersion         = "1.1.0"
val openTelemetryVersion  = "1.64.0" // aligned with otel4s 1.1.0
val catsEffectVersion     = "3.6.3"
val catsMtlVersion        = "1.6.0"
val squantsVersion        = "1.8.3"
val coulombVersion        = "0.9.1"
val munitCatsEffect       = "org.typelevel" %% "munit-cats-effect" % "2.1.0" % Test

lazy val root = (project in file("."))
  .aggregate(core, context, catsEffect, catsMtl, otel4s, squants, coulomb, alerts, alertsTestkit, alertsPrometheus)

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

/** Backend-neutral alert model on top of core metric definitions. */
lazy val alerts = project
  .dependsOn(core)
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

/** Renders alerts to Prometheus rule files; e2e-tested against a real Prometheus via Testcontainers. */
lazy val alertsPrometheus = (project in file("alerts-prometheus"))
  .dependsOn(alerts, otel4s % "test->compile", alertsTestkit % "test->compile")
  .settings(
    libraryDependencies ++= Seq(
      "io.circe"         %% "circe-yaml"                     % "1.15.0",
      munitCatsEffect,
      "com.dimafeng"     %% "testcontainers-scala-munit"     % "0.44.1"              % Test,
      "org.typelevel"    %% "otel4s-oteljava"                % otel4sVersion         % Test,
      "io.opentelemetry"  % "opentelemetry-exporter-otlp"    % openTelemetryVersion  % Test,
      "io.opentelemetry"  % "opentelemetry-sdk-extension-autoconfigure" % openTelemetryVersion % Test,
      "org.slf4j"         % "slf4j-simple"                   % "2.0.17"              % Test
    ),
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

/** Typed counter values from squants (`Information`, `Time`, ...), mapped onto `Long` / `Double`. */
lazy val squants = project
  .dependsOn(core, otel4s % "test->compile")
  .settings(
    libraryDependencies ++= Seq(
      "org.typelevel" %% "squants"                         % squantsVersion,
      "org.typelevel" %% "otel4s-oteljava-metrics-testkit" % otel4sVersion % Test,
      munitCatsEffect
    )
  )

/** Typed counter values from coulomb (`Quantity[V, U]` with the unit in the type), mapped onto `Long` / `Double`. */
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
