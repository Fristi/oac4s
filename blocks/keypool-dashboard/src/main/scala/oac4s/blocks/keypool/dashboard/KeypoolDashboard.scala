package oac4s.blocks.keypool.dashboard

import oac4s.LabelKey
import oac4s.alerts.Alert
import oac4s.blocks.keypool.metrics.*
import oac4s.dashboards.*
import oac4s.filter.*
import oac4s.signal.Signal
import scala.concurrent.duration.*

/** The rows a [[KeypoolDashboard]] can show. */
enum KeypoolRow:
  case Overview, Resources, Acquire, Usage, Destroyed

object KeypoolRow:
  val Default: List[KeypoolRow] = KeypoolRow.values.toList

/** Configures [[KeypoolDashboard]]. The defaults work out of the box.
  *
  * @param variables dashboard filters; every keypool metric declares `pool.name`, `job` and `instance`. Open keys, so
  *                  Grafana looks up their values, each narrowed by the ones before it.
  * @param rows      rows to show, in this order
  * @param alerts    shown in an `Alerts` row with their thresholds, e.g. `KeypoolAlerts.unsafeFrom().all`
  */
final case class KeypoolDashboardConfig(
    uid: String = "keypool",
    title: String = "Keypool",
    tags: List[String] = List("keypool"),
    variables: List[LabelKey[?]] = List(KeypoolAttributes.Job, KeypoolAttributes.Instance, KeypoolAttributes.PoolName),
    rows: List[KeypoolRow] = KeypoolRow.Default,
    alerts: List[Alert] = Nil,
    timeRange: FiniteDuration = 6.hours,
    refresh: Option[FiniteDuration] = Some(1.minute)
)

/** A dashboard over the connection pool metrics of keypool's otel4s module ([[oac4s.blocks.keypool.metrics]]). */
object KeypoolDashboard:
  private def count(state: KeypoolResourceState) =
    Signal.last(KeypoolResourceCount)(KeypoolResourceCount.resourceState === state)
  private val idle    = count(KeypoolResourceState.Idle)
  private val used    = count(KeypoolResourceState.Used)
  private val pending = Signal.last(KeypoolAcquirePending)(Filter.All())

  private def overview = Row(
    "Overview",
    List(
      Widget.Stat("Idle resources", Series.of(idle)()),
      Widget.Stat("Resources in use", Series.of(used)()),
      Widget.Stat("Pending acquires", Series.of(pending)()),
      Widget.Stat("p99 acquire time", Series.of(Signal.quantile(KeypoolAcquireDuration)(0.99, Filter.All()))())
    )
  )

  private def resources = Row(
    "Resources",
    List(
      Widget.TimeSeries(
        "Resources by state",
        List(Series.of(Signal.last(KeypoolResourceCount)(Filter.All()))(KeypoolResourceCount.resourceState, KeypoolResourceCount.poolName))
      ),
      Widget.TimeSeries(
        "Pending acquires",
        List(Series.of(pending)(KeypoolAcquirePending.poolName)),
        description = Some("Requests waiting for a resource: the pool is at its maximum, or resources are being created.")
      )
    )
  )

  private def acquire = Row(
    "Acquire",
    List(
      Widget.TimeSeries(
        "Acquire time",
        List(
          Series.of(Signal.quantile(KeypoolAcquireDuration)(0.5, Filter.All()))(KeypoolAcquireDuration.poolName).withLegend("p50"),
          Series.of(Signal.quantile(KeypoolAcquireDuration)(0.99, Filter.All()))(KeypoolAcquireDuration.poolName).withLegend("p99")
        )
      ),
      Widget.heatmap(KeypoolAcquireDuration)("Acquire time distribution"),
      Widget.TimeSeries("Resources created/s", List(Series.rate(KeypoolResourceCreateDuration)(Filter.All(), KeypoolResourceCreateDuration.poolName))),
      Widget.TimeSeries(
        "p99 create time",
        List(Series.of(Signal.quantile(KeypoolResourceCreateDuration)(0.99, Filter.All()))(KeypoolResourceCreateDuration.poolName))
      )
    )
  )

  private def usage = Row(
    "Usage",
    List(
      Widget.TimeSeries("Borrows/s", List(Series.rate(KeypoolResourceUseDuration)(Filter.All(), KeypoolResourceUseDuration.poolName))),
      Widget.TimeSeries(
        "Use time",
        List(
          Series.of(Signal.quantile(KeypoolResourceUseDuration)(0.5, Filter.All()))(KeypoolResourceUseDuration.poolName).withLegend("p50"),
          Series.of(Signal.quantile(KeypoolResourceUseDuration)(0.99, Filter.All()))(KeypoolResourceUseDuration.poolName).withLegend("p99")
        ),
        description = Some("Time between borrowing a resource and returning it to the pool.")
      ),
      Widget.heatmap(KeypoolResourceUseDuration)("Use time distribution")
    )
  )

  private def destroyed = Row(
    "Destroyed",
    List(
      Widget.TimeSeries(
        "Resources destroyed/s by reason",
        List(Series.rate(KeypoolResourceDestroyed)(Filter.All(), KeypoolResourceDestroyed.destroyReason)),
        description = Some("not_reusable usually follows failures; idle_timeout and max_idle are normal pool shrinking.")
      )
    )
  )

  private def row(r: KeypoolRow): Row = r match
    case KeypoolRow.Overview  => overview
    case KeypoolRow.Resources => resources
    case KeypoolRow.Acquire   => acquire
    case KeypoolRow.Usage     => usage
    case KeypoolRow.Destroyed => destroyed

  /** An alert's widget, opting out of the variables its metrics don't declare (e.g. alerts on other metrics). */
  private def alertWidget(a: Alert, variables: List[LabelKey[?]]): Widget =
    val undeclared = variables.filterNot(k => a.signal.metrics.forall(_.labels.exists(_.shared.exists(_ eq k))))
    Widget.forAlert(a, ignoreVariables = undeclared.toSet)

  def from(config: KeypoolDashboardConfig = KeypoolDashboardConfig()): Either[String, Dashboard] =
    val alerts = Option.when(config.alerts.nonEmpty)(Row("Alerts", config.alerts.map(alertWidget(_, config.variables)))).toList
    Dashboard.from(
      uid = config.uid,
      title = config.title,
      rows = config.rows.distinct.map(row) ++ alerts,
      variables = config.variables.map(k => Variable(k)),
      tags = config.tags,
      description = Some("keypool connection pool metrics (keypool-otel4s)"),
      timeRange = config.timeRange,
      refresh = config.refresh
    )

  /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
  def unsafeFrom(config: KeypoolDashboardConfig = KeypoolDashboardConfig()): Dashboard =
    from(config).fold(e => throw IllegalArgumentException(e), identity)
