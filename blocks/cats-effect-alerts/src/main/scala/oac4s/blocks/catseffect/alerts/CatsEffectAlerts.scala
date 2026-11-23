package oac4s.blocks.catseffect.alerts

import oac4s.{Label, LabelKey, MetricDef}
import oac4s.alerts.*
import oac4s.blocks.catseffect.metrics.*
import oac4s.filter.*
import scala.concurrent.duration.*

/** When one Cats Effect alert fires: thresholds in the alert's own scale (see [[CatsEffectAlertsConfig]]), evaluated
  * over `window`, firing once the threshold has been crossed for `pendingFor`.
  */
final case class AlertSettings(
    critical: Double,
    warning: Option[Double] = None,
    window: FiniteDuration = 5.minutes,
    pendingFor: Option[FiniteDuration] = Some(5.minutes)
)

/** Configures [[CatsEffectAlerts]]. The defaults work out of the box; `None` disables an alert.
  *
  * @param idPrefix       alert ids are `<idPrefix>-<alert>`, e.g. `cats-effect-cpu-starvation`
  * @param groupBy        one alert instance per combination; every Cats Effect metric declares `job` and `instance`
  *                       (the work-stealing pool metrics also `pool.id`, the CPU starvation metrics don't)
  * @param labels         added to every alert, e.g. a team or routing label
  * @param cpuStarvation  CPU starvation events in the window: the compute pool is too busy (or blocked) to run its
  *                       starvation checker on time
  * @param clockDrift     maximum clock drift (ms) in the window: how late the starvation checker ran
  * @param blockedThreads average compute threads in a blocking region; off by default, as `IO.blocking` use is
  *                       application specific
  * @param suspendedFibers average asynchronously suspended fibers, e.g. a fiber leak; off by default, as the normal
  *                       level depends on the application
  */
final case class CatsEffectAlertsConfig(
    idPrefix: String = "cats-effect",
    groupBy: List[LabelKey[?]] = List(CatsEffectAttributes.Job, CatsEffectAttributes.Instance),
    labels: Map[String, String] = Map.empty,
    cpuStarvation: Option[AlertSettings] = Some(AlertSettings(critical = 10, warning = Some(1), window = 10.minutes, pendingFor = None)),
    clockDrift: Option[AlertSettings] = Some(AlertSettings(critical = 1000, warning = Some(100))),
    blockedThreads: Option[AlertSettings] = None,
    suspendedFibers: Option[AlertSettings] = None
)

/** Alerts on the Cats Effect IO runtime metrics of otel4s' `IORuntimeMetrics` ([[oac4s.blocks.catseffect.metrics]]).
  * Disabled alerts are `None`.
  */
final case class CatsEffectAlerts private (
    cpuStarvation: Option[Alert],
    clockDrift: Option[Alert],
    blockedThreads: Option[Alert],
    suspendedFibers: Option[Alert]
):
  def all: List[Alert] = List(cpuStarvation, clockDrift, blockedThreads, suspendedFibers).flatten

object CatsEffectAlerts:
  def from(config: CatsEffectAlertsConfig = CatsEffectAlertsConfig()): Either[String, CatsEffectAlerts] =
    def id(name: String) = s"${config.idPrefix}-$name"

    val cpuStarvation = config.cpuStarvation.map { s =>
      grouped(CatsEffectRuntimeCpuStarvationCount, config)(groupBy =>
        Alert.Count.from(
          id = id("cpu-starvation"),
          description = "Cats Effect CPU starvation events",
          signal = Signal.count(CatsEffectRuntimeCpuStarvationCount)(Filter.All()),
          window = s.window,
          critical = s.critical,
          warning = s.warning,
          pendingFor = s.pendingFor,
          labels = config.labels,
          groupBy = groupBy
        )
      )
    }

    val clockDrift = config.clockDrift.map { s =>
      grouped(CatsEffectRuntimeCpuStarvationClockDriftCurrent, config)(groupBy =>
        Alert.Level.from(
          id = id("clock-drift"),
          description = "Cats Effect max clock drift of the starvation checker (ms)",
          signal = Signal.maxOverTime(CatsEffectRuntimeCpuStarvationClockDriftCurrent)(Filter.All()),
          window = s.window,
          critical = s.critical.round,
          warning = s.warning.map(_.round),
          pendingFor = s.pendingFor,
          labels = config.labels,
          groupBy = groupBy
        )
      )
    }

    val blockedThreads = config.blockedThreads.map { s =>
      grouped(CatsEffectRuntimeWstpComputeThreadBlockedCount, config)(groupBy =>
        Alert.Level.from(
          id = id("blocked-threads"),
          description = "Cats Effect compute threads in a blocking region",
          signal = Signal.avgOverTime(CatsEffectRuntimeWstpComputeThreadBlockedCount)(Filter.All()),
          window = s.window,
          critical = s.critical.round,
          warning = s.warning.map(_.round),
          pendingFor = s.pendingFor,
          labels = config.labels,
          groupBy = groupBy
        )
      )
    }

    val suspendedFibers = config.suspendedFibers.map { s =>
      grouped(CatsEffectRuntimeWstpComputeFiberSuspendedCount, config)(groupBy =>
        Alert.Level.from(
          id = id("suspended-fibers"),
          description = "Cats Effect asynchronously suspended fibers",
          signal = Signal.avgOverTime(CatsEffectRuntimeWstpComputeFiberSuspendedCount)(Filter.All()),
          window = s.window,
          critical = s.critical.round,
          warning = s.warning.map(_.round),
          pendingFor = s.pendingFor,
          labels = config.labels,
          groupBy = groupBy
        )
      )
    }

    val all    = List(cpuStarvation, clockDrift, blockedThreads, suspendedFibers)
    val errors = all.flatten.collect { case Left(e) => e }
    def get(a: Option[Either[String, Alert]]) = a.flatMap(_.toOption)
    Either.cond(
      errors.isEmpty,
      new CatsEffectAlerts(get(cpuStarvation), get(clockDrift), get(blockedThreads), get(suspendedFibers)),
      errors.mkString("; ")
    )

  /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
  def unsafeFrom(config: CatsEffectAlertsConfig = CatsEffectAlertsConfig()): CatsEffectAlerts =
    from(config).fold(e => throw IllegalArgumentException(e), identity)

  /** Single-metric alerts group by labels of their metric: the metric's labels for the configured shared keys. */
  private def grouped(metric: MetricDef[?], config: CatsEffectAlertsConfig)(
      alert: List[Label[?, ?]] => Either[String, Alert]
  ): Either[String, Alert] =
    val labels  = config.groupBy.map(k => k -> metric.labels.find(_.shared.exists(_ eq k)))
    val missing = labels.collect { case (k, None) => k.key }
    if missing.nonEmpty then Left(s"${metric.name} has no label for groupBy ${missing.mkString(", ")}")
    else alert(labels.flatMap(_._2))

object AlertSettings:
  /** The blocked-threads alert's settings when enabled: warning above 10, critical above 50 blocked compute threads. */
  val BlockedThreads: AlertSettings = AlertSettings(critical = 50, warning = Some(10))

  /** The suspended-fibers alert's settings when enabled: warning above 10000, critical above 100000 fibers. */
  val SuspendedFibers: AlertSettings = AlertSettings(critical = 100000, warning = Some(10000))
