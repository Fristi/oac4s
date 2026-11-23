package oac4s.blocks.catseffect.dashboard

import oac4s.LabelKey
import oac4s.alerts.Alert
import oac4s.blocks.catseffect.metrics.*
import oac4s.dashboards.*
import oac4s.filter.*
import oac4s.signal.Signal
import scala.concurrent.duration.*

/** The rows a [[CatsEffectDashboard]] can show. */
enum CatsEffectRow:
  case Overview, CpuStarvation, Compute, WorkerThreads, LocalQueues, TimerHeaps, Pollers

object CatsEffectRow:
  val Default: List[CatsEffectRow] = CatsEffectRow.values.toList

/** Configures [[CatsEffectDashboard]]. The defaults work out of the box.
  *
  * @param variables dashboard filters; every Cats Effect metric declares `job` and `instance`, the work-stealing pool
  *                  metrics also `pool.id` and the per worker metrics `worker.index`. A widget ignores the variables
  *                  its metrics don't declare. Open keys, so Grafana looks up their values, each narrowed by the ones
  *                  before it.
  * @param rows      rows to show, in this order
  * @param alerts    shown in an `Alerts` row with their thresholds, e.g. `CatsEffectAlerts.unsafeFrom().all`
  */
final case class CatsEffectDashboardConfig(
    uid: String = "cats-effect",
    title: String = "Cats Effect runtime",
    tags: List[String] = List("cats-effect"),
    variables: List[LabelKey[?]] = List(CatsEffectAttributes.Job, CatsEffectAttributes.Instance, CatsEffectAttributes.PoolId),
    rows: List[CatsEffectRow] = CatsEffectRow.Default,
    alerts: List[Alert] = Nil,
    timeRange: FiniteDuration = 6.hours,
    refresh: Option[FiniteDuration] = Some(1.minute)
)

/** A dashboard over the Cats Effect IO runtime metrics of otel4s' `IORuntimeMetrics`
  * ([[oac4s.blocks.catseffect.metrics]]), after Grafana dashboard 21487.
  */
object CatsEffectDashboard:
  private val driftCurrent = Signal.last(CatsEffectRuntimeCpuStarvationClockDriftCurrent)(Filter.All())
  private val driftMax     = Signal.last(CatsEffectRuntimeCpuStarvationClockDriftMax)(Filter.All())
  private val threads      = Signal.last(CatsEffectRuntimeWstpComputeThreadCount)(Filter.All())
  private val active       = Signal.last(CatsEffectRuntimeWstpComputeThreadActiveCount)(Filter.All())
  private val searching    = Signal.last(CatsEffectRuntimeWstpComputeThreadSearchingCount)(Filter.All())
  private val blocked      = Signal.last(CatsEffectRuntimeWstpComputeThreadBlockedCount)(Filter.All())
  private val enqueued     = Signal.last(CatsEffectRuntimeWstpComputeFiberEnqueuedCount)(Filter.All())
  private val suspended    = Signal.last(CatsEffectRuntimeWstpComputeFiberSuspendedCount)(Filter.All())

  private def overview = Row(
    "Overview",
    List(
      Widget.Stat("Clock drift", Series.of(driftCurrent)(), width = 4),
      Widget.Stat("CPU starvations", Series.count(CatsEffectRuntimeCpuStarvationCount)(Filter.All()), reduce = Reduce.Sum, width = 4),
      Widget.Stat("Worker threads", Series.of(threads)(), width = 4),
      Widget.Stat("Active threads", Series.of(active)(), width = 4),
      Widget.Stat("Blocked threads", Series.of(blocked)(), width = 4),
      Widget.Stat("Suspended fibers", Series.of(suspended)(), width = 4)
    )
  )

  private def cpuStarvation = Row(
    "CPU starvation",
    List(
      Widget.TimeSeries(
        "CPU starvations",
        List(Series.count(CatsEffectRuntimeCpuStarvationCount)(Filter.All(), CatsEffectRuntimeCpuStarvationCount.instance)),
        description = Some("Times the starvation checker ran later than the threshold: the compute pool is overloaded or blocked.")
      ),
      Widget.TimeSeries(
        "Clock drift",
        List(
          Series.of(driftCurrent)(CatsEffectRuntimeCpuStarvationClockDriftCurrent.instance).withLegend("current"),
          Series.of(driftMax)(CatsEffectRuntimeCpuStarvationClockDriftMax.instance).withLegend("max")
        ),
        description = Some("How late the starvation checker ran.")
      )
    )
  )

  private def compute = Row(
    "Compute pool",
    List(
      Widget.TimeSeries(
        "Threads",
        List(
          Series.of(threads)(CatsEffectRuntimeWstpComputeThreadCount.poolId).withLegend("workers"),
          Series.of(active)(CatsEffectRuntimeWstpComputeThreadActiveCount.poolId).withLegend("active"),
          Series.of(searching)(CatsEffectRuntimeWstpComputeThreadSearchingCount.poolId).withLegend("searching"),
          Series.of(blocked)(CatsEffectRuntimeWstpComputeThreadBlockedCount.poolId).withLegend("blocked")
        )
      ),
      Widget.TimeSeries(
        "Fibers",
        List(
          Series.of(enqueued)(CatsEffectRuntimeWstpComputeFiberEnqueuedCount.poolId).withLegend("enqueued"),
          Series.of(suspended)(CatsEffectRuntimeWstpComputeFiberSuspendedCount.poolId).withLegend("suspended")
        ),
        description = Some("Enqueued: waiting in the local queues. Suspended: asynchronously waiting, e.g. on I/O or a timer.")
      )
    )
  )

  private def workerThreads = Row(
    "Worker threads",
    List(
      Widget.TimeSeries(
        "Events/s",
        List(
          Series.rate(CatsEffectRuntimeWstpWorkerThreadEventCount)(
            Filter.All(),
            CatsEffectRuntimeWstpWorkerThreadEventCount.workerIndex,
            CatsEffectRuntimeWstpWorkerThreadEventCount.threadEvent
          )
        )
      ),
      Widget.TimeSeries(
        "Idle time",
        List(
          Series.expr(Signal.perSecond(Signal.count(CatsEffectRuntimeWstpWorkerThreadIdleDuration)(Filter.All())) / 1e9)(
            CatsEffectAttributes.WorkerIndex
          )
        ),
        description = Some("Fraction of the time each worker thread was idle (parked).")
      )
    )
  )

  private def localQueues = Row(
    "Local queues",
    List(
      Widget.TimeSeries(
        "Enqueued fibers",
        List(
          Series.of(Signal.last(CatsEffectRuntimeWstpWorkerLocalqueueFiberEnqueuedCount)(Filter.All()))(
            CatsEffectRuntimeWstpWorkerLocalqueueFiberEnqueuedCount.workerIndex
          )
        )
      ),
      Widget.TimeSeries(
        "Fibers enqueued/s",
        List(Series.rate(CatsEffectRuntimeWstpWorkerLocalqueueFiberCount)(Filter.All(), CatsEffectRuntimeWstpWorkerLocalqueueFiberCount.workerIndex))
      ),
      Widget.TimeSeries(
        "Fibers stolen/s",
        List(Series.rate(CatsEffectRuntimeWstpWorkerLocalqueueFiberStolenCount)(Filter.All(), CatsEffectRuntimeWstpWorkerLocalqueueFiberStolenCount.workerIndex)),
        description = Some("Fibers taken from this queue by other, idle worker threads.")
      ),
      Widget.TimeSeries(
        "Successful steal attempts/s",
        List(
          Series.rate(CatsEffectRuntimeWstpWorkerLocalqueueFiberStealAttemptCount)(
            Filter.All(),
            CatsEffectRuntimeWstpWorkerLocalqueueFiberStealAttemptCount.workerIndex
          )
        )
      ),
      Widget.TimeSeries(
        "Fibers spilled over/s",
        List(
          Series.rate(CatsEffectRuntimeWstpWorkerLocalqueueFiberSpilloverCount)(
            Filter.All(),
            CatsEffectRuntimeWstpWorkerLocalqueueFiberSpilloverCount.workerIndex
          )
        ),
        description = Some("Fibers moved to the external queue because the local queue was full.")
      )
    )
  )

  private def timerHeaps = Row(
    "Timer heaps",
    List(
      Widget.TimeSeries(
        "Next timer due",
        List(Series.of(Signal.last(CatsEffectRuntimeWstpWorkerTimerheapNextDue)(Filter.All()))(CatsEffectRuntimeWstpWorkerTimerheapNextDue.workerIndex)),
        description = Some("0 when no timer is outstanding.")
      ),
      Widget.TimeSeries(
        "Outstanding timers",
        List(
          Series.of(Signal.last(CatsEffectRuntimeWstpWorkerTimerheapOutstandingCount)(Filter.All()))(
            CatsEffectRuntimeWstpWorkerTimerheapOutstandingCount.workerIndex
          )
        )
      ),
      Widget.TimeSeries(
        "Timers/s by state",
        List(Series.rate(CatsEffectRuntimeWstpWorkerTimerheapTimerCount)(Filter.All(), CatsEffectRuntimeWstpWorkerTimerheapTimerCount.timerState))
      ),
      Widget.TimeSeries(
        "Heap packs/s",
        List(Series.rate(CatsEffectRuntimeWstpWorkerTimerheapPackedCount)(Filter.All(), CatsEffectRuntimeWstpWorkerTimerheapPackedCount.workerIndex)),
        description = Some("Times a timer heap removed its canceled timers.")
      )
    )
  )

  private def pollers = Row(
    "Pollers",
    List(
      Widget.TimeSeries(
        "Outstanding operations",
        List(
          Series.of(Signal.last(CatsEffectRuntimeWstpWorkerPollerOperationOutstandingCount)(Filter.All()))(
            CatsEffectRuntimeWstpWorkerPollerOperationOutstandingCount.pollerOperation
          )
        )
      ),
      Widget.TimeSeries(
        "Operations/s",
        List(
          Series.rate(CatsEffectRuntimeWstpWorkerPollerOperationCount)(
            Filter.All(),
            CatsEffectRuntimeWstpWorkerPollerOperationCount.pollerOperation,
            CatsEffectRuntimeWstpWorkerPollerOperationCount.pollerOperationStatus
          )
        )
      )
    )
  )

  private def row(r: CatsEffectRow): Row = r match
    case CatsEffectRow.Overview      => overview
    case CatsEffectRow.CpuStarvation => cpuStarvation
    case CatsEffectRow.Compute       => compute
    case CatsEffectRow.WorkerThreads => workerThreads
    case CatsEffectRow.LocalQueues   => localQueues
    case CatsEffectRow.TimerHeaps    => timerHeaps
    case CatsEffectRow.Pollers       => pollers

  /** The variables some metric of `w` doesn't declare: the CPU starvation metrics have no `pool.id`, for example. */
  private def undeclared(w: Widget, variables: List[LabelKey[?]]): Set[LabelKey[?]] =
    variables.filterNot(k => w.metrics.forall(_.labels.exists(_.shared.exists(_ eq k)))).toSet

  /** `w`, ignoring the variables its metrics don't declare. */
  private def scoped(w: Widget, variables: List[LabelKey[?]]): Widget = w match
    case t: Widget.TimeSeries => t.copy(ignoreVariables = undeclared(t, variables))
    case s: Widget.Stat       => s.copy(ignoreVariables = undeclared(s, variables))
    case other                => other

  def from(config: CatsEffectDashboardConfig = CatsEffectDashboardConfig()): Either[String, Dashboard] =
    val alerts = Option.when(config.alerts.nonEmpty)(Row("Alerts", config.alerts.map(Widget.forAlert(_)))).toList
    val rows   = (config.rows.distinct.map(row) ++ alerts).map(r => r.copy(widgets = r.widgets.map(scoped(_, config.variables))))
    val unused = config.variables.filterNot(k => CatsEffectMetrics.all.exists(_.labels.exists(_.shared.exists(_ eq k))))
    if unused.nonEmpty then Left(s"no Cats Effect metric declares variable ${unused.map(_.key).mkString(", ")}")
    else
      Dashboard.from(
        uid = config.uid,
        title = config.title,
        rows = rows,
        variables = config.variables.map(k => Variable(k)),
        tags = config.tags,
        description = Some("Cats Effect IO runtime metrics (otel4s IORuntimeMetrics)"),
        timeRange = config.timeRange,
        refresh = config.refresh
      )

  /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
  def unsafeFrom(config: CatsEffectDashboardConfig = CatsEffectDashboardConfig()): Dashboard =
    from(config).fold(e => throw IllegalArgumentException(e), identity)
