/** Generates oac4s metric definitions from OpenTelemetry semantic convention YAML. */
lazy val root = (project in file("."))
  .enablePlugins(SbtPlugin)
  .settings(
    name         := "sbt-oac4s-semconv",
    organization := "oac4s",
    libraryDependencies ++= Seq(
      "org.snakeyaml"  % "snakeyaml-engine" % "2.10",
      "org.scalameta" %% "munit"            % "1.1.0" % Test
    )
  )
