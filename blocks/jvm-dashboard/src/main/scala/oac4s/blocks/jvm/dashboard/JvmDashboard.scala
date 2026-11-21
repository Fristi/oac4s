package oac4s.blocks.jvm.dashboard

import oac4s.LabelKey
import oac4s.alerts.Alert
import oac4s.blocks.jvm.metrics.*
import oac4s.dashboards.*
import oac4s.filter.*
import oac4s.signal.Signal
import scala.concurrent.duration.*

/** The rows a [[JvmDashboard]] can show. `FileDescriptors` needs the experimental metrics of the OpenTelemetry Java
  * runtime-telemetry, so it is not shown by default.
  */
enum JvmRow:
  case Overview, Memory, Gc, Threads, Cpu, Classes, FileDescriptors

object JvmRow:
  /** Rows over the metrics the OpenTelemetry Java runtime-telemetry exports by default. */
  val Default: List[JvmRow] = List(Overview, Memory, Gc, Threads, Cpu, Classes)

/** Configures [[JvmDashboard]]. The defaults work out of the box.
  *
  * @param variables dashboard filters; every JVM metric declares `job` and `instance`. Open keys, so Grafana looks up
  *                  their values, each narrowed by the ones before it.
  * @param rows      rows to show, in this order; add [[JvmRow.FileDescriptors]] when experimental metrics are on
  * @param alerts    shown in an `Alerts` row with their thresholds, e.g. `JvmAlerts.unsafeFrom().all`
  */
final case class JvmDashboardConfig(
    uid: String = "jvm",
    title: String = "JVM",
    tags: List[String] = List("jvm"),
    variables: List[LabelKey[?]] = List(JvmAttributes.Job, JvmAttributes.Instance),
    rows: List[JvmRow] = JvmRow.Default,
    alerts: List[Alert] = Nil,
    timeRange: FiniteDuration = 6.hours,
    refresh: Option[FiniteDuration] = Some(1.minute)
)

/** A dashboard over the JVM runtime metrics of the OpenTelemetry semantic conventions ([[oac4s.blocks.jvm.metrics]]),
  * as exported by the OpenTelemetry Java runtime-telemetry instrumentation.
  */
object JvmDashboard:
  private val heapUsed      = Signal.last(JvmMemoryUsed)(JvmMemoryUsed.memoryType === JvmMemoryType.Heap)
  private val heapCommitted = Signal.last(JvmMemoryCommitted)(JvmMemoryCommitted.memoryType === JvmMemoryType.Heap)
  private val heapLimit     = Signal.last(JvmMemoryLimit)(JvmMemoryLimit.memoryType === JvmMemoryType.Heap)
  private val heapAfterGc   = Signal.last(JvmMemoryUsedAfterLastGc)(JvmMemoryUsedAfterLastGc.memoryType === JvmMemoryType.Heap)

  private def overview = Row(
    "Overview",
    List(
      Widget.Stat("Heap used", Series.of(heapUsed)()),
      Widget.Stat("Live threads", Series.of(Signal.last(JvmThreadCount)(Filter.All()))()),
      Widget.Stat("CPU utilization", Series.of(Signal.last(JvmCpuRecentUtilization)(Filter.All()))(), reduce = Reduce.Mean),
      Widget.Stat("Loaded classes", Series.of(Signal.last(JvmClassCount)(Filter.All()))())
    )
  )

  private def memory = Row(
    "Memory",
    List(
      Widget.TimeSeries(
        "Heap",
        List(
          Series.of(heapUsed)(JvmMemoryUsed.instance).withLegend("used"),
          Series.of(heapCommitted)(JvmMemoryCommitted.instance).withLegend("committed"),
          Series.of(heapLimit)(JvmMemoryLimit.instance).withLegend("limit")
        )
      ),
      Widget.TimeSeries(
        "Heap used after GC (fraction of the limit)",
        List(Series.expr(heapAfterGc / heapLimit)(JvmAttributes.Instance).withLegend("after GC")),
        description = Some("A heap that stays full right after collections points to a leak or an undersized heap.")
      ),
      Widget.TimeSeries(
        "Heap used by pool",
        List(Series.of(heapUsed)(JvmMemoryUsed.memoryPoolName, JvmMemoryUsed.instance))
      ),
      Widget.TimeSeries(
        "Non-heap used by pool",
        List(Series.of(Signal.last(JvmMemoryUsed)(JvmMemoryUsed.memoryType === JvmMemoryType.NonHeap))(JvmMemoryUsed.memoryPoolName, JvmMemoryUsed.instance))
      )
    )
  )

  private def gc = Row(
    "Garbage collection",
    List(
      Widget.TimeSeries(
        "Time spent in GC (fraction, per minute)",
        List(Series.expr(Signal.sum(JvmGcDuration)(Filter.All()) / 60)(JvmAttributes.Instance).over(1.minute).withLegend("GC")),
        description = Some("Seconds of GC pauses per second of wall-clock time.")
      ),
      Widget.TimeSeries("Collections/s", List(Series.rate(JvmGcDuration)(Filter.All(), JvmGcDuration.gcName, JvmGcDuration.gcAction))),
      Widget.TimeSeries(
        "p99 GC duration",
        List(Series.of(Signal.quantile(JvmGcDuration)(0.99, Filter.All()))(JvmGcDuration.gcName))
      ),
      Widget.heatmap(JvmGcDuration)("GC duration distribution")
    )
  )

  private def threads = Row(
    "Threads",
    List(
      Widget.TimeSeries("Threads by state", List(Series.of(Signal.last(JvmThreadCount)(Filter.All()))(JvmThreadCount.threadState))),
      Widget.TimeSeries("Daemon threads", List(Series.of(Signal.last(JvmThreadCount)(Filter.All()))(JvmThreadCount.threadDaemon)))
    )
  )

  private def cpu = Row(
    "CPU",
    List(
      Widget.TimeSeries(
        "CPU utilization",
        List(Series.of(Signal.last(JvmCpuRecentUtilization)(Filter.All()))(JvmCpuRecentUtilization.instance)),
        description = Some("Recent process CPU utilization reported by the JVM, as a fraction of the available processors.")
      ),
      Widget.TimeSeries("CPU time (cores busy)", List(Series.rate(JvmCpuTime)(Filter.All(), JvmCpuTime.instance))),
      Widget.Stat("Available processors", Series.of(Signal.last(JvmCpuCount)(Filter.All()))())
    )
  )

  private def classes = Row(
    "Classes",
    List(
      Widget.TimeSeries("Loaded classes", List(Series.of(Signal.last(JvmClassCount)(Filter.All()))(JvmClassCount.instance))),
      Widget.TimeSeries(
        "Classes loaded and unloaded/s",
        List(
          Series.rate(JvmClassLoaded)(Filter.All()).withLegend("loaded"),
          Series.rate(JvmClassUnloaded)(Filter.All()).withLegend("unloaded")
        )
      )
    )
  )

  private def fileDescriptors = Row(
    "File descriptors",
    List(
      Widget.TimeSeries(
        "Open file descriptors",
        List(
          Series.of(Signal.last(JvmFileDescriptorCount)(Filter.All()))(JvmFileDescriptorCount.instance).withLegend("open"),
          Series.of(Signal.last(JvmFileDescriptorLimit)(Filter.All()))(JvmFileDescriptorLimit.instance).withLegend("limit")
        )
      )
    )
  )

  private def row(r: JvmRow): Row = r match
    case JvmRow.Overview        => overview
    case JvmRow.Memory          => memory
    case JvmRow.Gc              => gc
    case JvmRow.Threads         => threads
    case JvmRow.Cpu             => cpu
    case JvmRow.Classes         => classes
    case JvmRow.FileDescriptors => fileDescriptors

  /** An alert's widget, opting out of the variables its metrics don't declare (e.g. alerts on other metrics). */
  private def alertWidget(a: Alert, variables: List[LabelKey[?]]): Widget =
    val undeclared = variables.filterNot(k => a.signal.metrics.forall(_.labels.exists(_.shared.exists(_ eq k))))
    Widget.forAlert(a, ignoreVariables = undeclared.toSet)

  def from(config: JvmDashboardConfig = JvmDashboardConfig()): Either[String, Dashboard] =
    val alerts = Option.when(config.alerts.nonEmpty)(Row("Alerts", config.alerts.map(alertWidget(_, config.variables)))).toList
    Dashboard.from(
      uid = config.uid,
      title = config.title,
      rows = config.rows.distinct.map(row) ++ alerts,
      variables = config.variables.map(k => Variable(k)),
      tags = config.tags,
      description = Some("JVM runtime metrics (OpenTelemetry semantic conventions)"),
      timeRange = config.timeRange,
      refresh = config.refresh
    )

  /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
  def unsafeFrom(config: JvmDashboardConfig = JvmDashboardConfig()): Dashboard =
    from(config).fold(e => throw IllegalArgumentException(e), identity)
