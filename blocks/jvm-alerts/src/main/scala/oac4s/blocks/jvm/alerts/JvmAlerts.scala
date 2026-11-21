package oac4s.blocks.jvm.alerts

import oac4s.{Label, LabelKey, LevelDef}
import oac4s.alerts.*
import oac4s.blocks.jvm.metrics.*
import oac4s.filter.*
import scala.concurrent.duration.*

/** When one JVM alert fires: thresholds in the alert's own scale (see [[JvmAlertsConfig]]), evaluated over `window`,
  * firing once the threshold has been crossed for `pendingFor`.
  */
final case class AlertSettings(
    critical: Double,
    warning: Option[Double] = None,
    window: FiniteDuration = 5.minutes,
    pendingFor: Option[FiniteDuration] = Some(5.minutes)
)

/** Configures [[JvmAlerts]]. The defaults work out of the box; `None` disables an alert.
  *
  * @param idPrefix        alert ids are `<idPrefix>-<alert>`, e.g. `jvm-heap-after-gc`
  * @param groupBy         one alert instance per combination; every JVM metric declares `job` and `instance`
  * @param labels          added to every alert, e.g. a team or routing label
  * @param heapAfterGc     heap in use after the last collection, as a fraction of the heap limit: a heap that stays
  *                        full after GC is a leak or an undersized heap
  * @param gcOverhead      fraction of wall-clock time spent in garbage collection
  * @param cpu             average recent process CPU utilization, as a fraction of the available processors
  * @param fileDescriptors open file descriptors as a fraction of the limit; off by default, as the OpenTelemetry Java
  *                        runtime-telemetry only exports `jvm.file_descriptor.*` with experimental metrics enabled
  * @param threads         live platform threads; off by default, as a sane limit depends on the application
  */
final case class JvmAlertsConfig(
    idPrefix: String = "jvm",
    groupBy: List[LabelKey[?]] = List(JvmAttributes.Job, JvmAttributes.Instance),
    labels: Map[String, String] = Map.empty,
    heapAfterGc: Option[AlertSettings] = Some(AlertSettings(critical = 0.9, warning = Some(0.8))),
    gcOverhead: Option[AlertSettings] = Some(AlertSettings(critical = 0.25, warning = Some(0.1))),
    cpu: Option[AlertSettings] = Some(AlertSettings(critical = 0.95, warning = Some(0.8), window = 10.minutes)),
    fileDescriptors: Option[AlertSettings] = None,
    threads: Option[AlertSettings] = None
)

/** Alerts on the JVM runtime metrics of the OpenTelemetry semantic conventions ([[oac4s.blocks.jvm.metrics]]), as
  * exported by the OpenTelemetry Java runtime-telemetry instrumentation. Disabled alerts are `None`.
  */
final case class JvmAlerts private (
    heapAfterGc: Option[Alert],
    gcOverhead: Option[Alert],
    cpu: Option[Alert],
    fileDescriptors: Option[Alert],
    threads: Option[Alert]
):
  def all: List[Alert] = List(heapAfterGc, gcOverhead, cpu, fileDescriptors, threads).flatten

object JvmAlerts:
  private val heap = JvmMemoryUsedAfterLastGc.memoryType === JvmMemoryType.Heap

  def from(config: JvmAlertsConfig = JvmAlertsConfig()): Either[String, JvmAlerts] =
    def id(name: String) = s"${config.idPrefix}-$name"

    // Pools without a maximum (e.g. G1 eden) report no limit, but are close to empty right after a collection.
    val heapAfterGc = config.heapAfterGc.map { s =>
      Alert.Expr.from(
        id = id("heap-after-gc"),
        description = "JVM heap used after GC (fraction of the limit)",
        signal = Signal.last(JvmMemoryUsedAfterLastGc)(heap) /
          Signal.last(JvmMemoryLimit)(JvmMemoryLimit.memoryType === JvmMemoryType.Heap),
        window = s.window,
        critical = s.critical,
        warning = s.warning,
        pendingFor = s.pendingFor,
        labels = config.labels,
        groupBy = config.groupBy
      )
    }

    val gcOverhead = config.gcOverhead.map { s =>
      Alert.Expr.from(
        id = id("gc-overhead"),
        description = "JVM time spent in GC (fraction)",
        signal = Signal.sum(JvmGcDuration)(Filter.All()) / (s.window.toMillis / 1000.0),
        window = s.window,
        critical = s.critical,
        warning = s.warning,
        pendingFor = s.pendingFor,
        labels = config.labels,
        groupBy = config.groupBy
      )
    }

    val cpu = config.cpu.map { s =>
      level(JvmCpuRecentUtilization, config)(groupBy =>
        Alert.Level.from(
          id = id("cpu"),
          description = "JVM process CPU utilization",
          signal = Signal.avgOverTime(JvmCpuRecentUtilization)(Filter.All()),
          window = s.window,
          critical = s.critical,
          warning = s.warning,
          pendingFor = s.pendingFor,
          labels = config.labels,
          groupBy = groupBy
        )
      )
    }

    val fileDescriptors = config.fileDescriptors.map { s =>
      Alert.Expr.from(
        id = id("file-descriptors"),
        description = "JVM open file descriptors (fraction of the limit)",
        signal = Signal.last(JvmFileDescriptorCount)(Filter.All()) / Signal.last(JvmFileDescriptorLimit)(Filter.All()),
        window = s.window,
        critical = s.critical,
        warning = s.warning,
        pendingFor = s.pendingFor,
        labels = config.labels,
        groupBy = config.groupBy
      )
    }

    val threads = config.threads.map { s =>
      level(JvmThreadCount, config)(groupBy =>
        Alert.Level.from(
          id = id("threads"),
          description = "JVM live platform threads",
          signal = Signal.last(JvmThreadCount)(Filter.All()),
          window = s.window,
          critical = s.critical.round,
          warning = s.warning.map(_.round),
          pendingFor = s.pendingFor,
          labels = config.labels,
          groupBy = groupBy
        )
      )
    }

    val all    = List(heapAfterGc, gcOverhead, cpu, fileDescriptors, threads)
    val errors = all.flatten.collect { case Left(e) => e }
    def get(a: Option[Either[String, Alert]]) = a.flatMap(_.toOption)
    Either.cond(
      errors.isEmpty,
      new JvmAlerts(get(heapAfterGc), get(gcOverhead), get(cpu), get(fileDescriptors), get(threads)),
      errors.mkString("; ")
    )

  /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
  def unsafeFrom(config: JvmAlertsConfig = JvmAlertsConfig()): JvmAlerts =
    from(config).fold(e => throw IllegalArgumentException(e), identity)

  /** `Alert.Level` groups by labels of its metric: the metric's labels for the configured shared keys. */
  private def level(metric: LevelDef[?], config: JvmAlertsConfig)(
      alert: List[Label[?, ?]] => Either[String, Alert]
  ): Either[String, Alert] =
    val labels  = config.groupBy.map(k => k -> metric.labels.find(_.shared.exists(_ eq k)))
    val missing = labels.collect { case (k, None) => k.key }
    if missing.nonEmpty then Left(s"${metric.name} has no label for groupBy ${missing.mkString(", ")}")
    else alert(labels.flatMap(_._2))

object AlertSettings:
  /** The file descriptor alert's settings when enabled: warning at 80%, critical at 90% of the limit. */
  val FileDescriptors: AlertSettings = AlertSettings(critical = 0.9, warning = Some(0.8))
