package oac4s.semconv

import sbt.*
import sbt.Keys.*
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/** Generates oac4s metric definitions from OpenTelemetry semantic convention YAML into `Compile / sourceManaged`.
  * Enable it on a project depending on oac4s `core`:
  * {{{
  * lazy val jvmMetrics = project
  *   .enablePlugins(Oac4sSemconvPlugin)
  *   .settings(
  *     semconvSources          := Seq(baseDirectory.value / "semconv" / "metrics.yaml", baseDirectory.value / "semconv" / "registry.yaml"),
  *     semconvPackage          := "com.example.jvm",
  *     semconvPrefix           := "Jvm",
  *     semconvHistogramBuckets := Map("jvm.gc.duration" -> Seq(0.01, 0.1, 1, 10))
  *   )
  * }}}
  */
object Oac4sSemconvPlugin extends AutoPlugin:
  override def requires = plugins.JvmPlugin

  object autoImport:
    val semconvSources = settingKey[Seq[File]]("Semantic convention YAML files; attribute refs are resolved across all of them")
    val semconvPackage = settingKey[String]("Package of the generated definitions")
    val semconvPrefix  = settingKey[String]("Names the <prefix>Attributes and <prefix>Metrics objects")
    val semconvStripAttributePrefix =
      settingKey[String]("Left off attribute ids when naming label keys and labels, e.g. \"jvm.\"")
    val semconvStability = settingKey[Set[String]]("Stability levels of the metrics and attributes to generate")
    val semconvRequirementLevels =
      settingKey[Set[String]]("Requirement levels of the attributes that become labels (default: all but opt_in)")
    val semconvHistogramBuckets =
      settingKey[Map[String, Seq[Double]]]("Bucket boundaries per histogram metric name; required for every histogram")
    val semconvExtraLabels = settingKey[Seq[String]]("Open string labels added to every metric, e.g. job, instance")
    val semconvMetrics     = settingKey[Option[Set[String]]]("Only generate these metric names; None generates all")
    val semconvGenerate    = taskKey[Seq[File]]("Generates the oac4s metric definitions")

  import autoImport.*

  override def projectSettings: Seq[Setting[?]] = Seq(
    semconvSources              := Nil,
    semconvPrefix               := "Semconv",
    semconvStripAttributePrefix := "",
    semconvStability            := GeneratorConfig.DefaultStability,
    semconvRequirementLevels    := GeneratorConfig.DefaultRequirementLevels,
    semconvHistogramBuckets     := Map.empty,
    semconvExtraLabels          := Nil,
    semconvMetrics              := None,
    // Uncached: the YAML is read on every run (cheap), and the file is only rewritten when the output changes.
    semconvGenerate := Def.uncached {
      val sources = semconvSources.value.toList
      val base    = (ThisBuild / baseDirectory).value.toPath
      val config = GeneratorConfig(
        pkg = semconvPackage.?.value.getOrElse(sys.error("semconvPackage must be set")),
        prefix = semconvPrefix.value,
        stripAttributePrefix = semconvStripAttributePrefix.value,
        stability = semconvStability.value,
        requirementLevels = semconvRequirementLevels.value,
        histogramBuckets = semconvHistogramBuckets.value,
        extraLabels = semconvExtraLabels.value,
        metrics = semconvMetrics.value,
        source = sources.map(f => base.relativize(f.toPath.toAbsolutePath).toString).mkString(", ")
      )
      val out = (Compile / sourceManaged).value / "oac4s-semconv" / s"${config.prefix}Metrics.scala"
      val source =
        for
          _       <- Either.cond(sources.nonEmpty, (), "semconvSources is empty")
          metrics <- SemconvParser.parse(sources.map(_.toPath))
          code    <- ScalaRenderer.render(metrics, config)
        yield code
      source match
        case Left(e) => sys.error(s"sbt-oac4s-semconv: $e")
        case Right(code) =>
          // Only rewrite on change, so an unchanged model doesn't trigger recompilation.
          if !out.exists || IO.read(out, StandardCharsets.UTF_8) != code then
            Files.createDirectories(out.toPath.getParent)
            IO.write(out, code, StandardCharsets.UTF_8)
          Seq(out)
    },
    Compile / sourceGenerators += semconvGenerate.taskValue
  )
