package oac4s.alerts.testkit

import cats.effect.kernel.{Ref, Sync}
import cats.syntax.all.*
import oac4s.alerts.{Alert, OnMissingData, Severity, Signal}
import scala.concurrent.duration.*

/** Prometheus-style state of one alert instance: an (alert, severity) rule for one group. */
enum AlertState:
  case Inactive
  /** Condition has held since `since`, but not yet for the alert's `pendingFor`. */
  case Pending(since: FiniteDuration)
  /** Firing since `since`. */
  case Firing(since: FiniteDuration)
  /** The group has had no data since `since`, and the alert shows or notifies that (see [[OnMissingData]]). */
  case NoData(since: FiniteDuration)

/** One alert instance: a rule (alert id and severity) for one group (values of the alert's `groupBy` labels; empty
  * when ungrouped).
  */
final case class InstanceKey(alertId: String, severity: Severity, group: Map[String, String] = Map.empty)

final case class Transition(
    at: FiniteDuration,
    alertId: String,
    severity: Severity,
    from: AlertState,
    to: AlertState,
    group: Map[String, String] = Map.empty
)

/** Owns a manually advanced clock and evaluates alerts over samples recorded through [[recorder]].
  *
  * Time starts at 0 and only moves via [[advance]]. Rules are evaluated at every multiple of the evaluation
  * interval, mirroring Prometheus' rule evaluation loop. A sample recorded at the current time is first seen by
  * the next evaluation tick.
  *
  * Grouped alerts are evaluated per group: every expected group (the cross product of the grouping labels' values)
  * plus any other group seen in the data. A group without data (fewer than `max(1, minEvents)` base events in the
  * window) follows the alert's [[OnMissingData]]: counts evaluate as zero or other signals keep their state
  * (`Default`), the instances resolve (`Resolve`), or the critical instance goes to [[AlertState.NoData]]
  * (`ShowNoData`, `NotifyNoData`).
  *
  * {{{
  * for
  *   rt  <- TestAlertRuntime.manual[IO](alerts)
  *   alg  = TestCounterAlgebra[IO](rt.recorder)
  *   ctr <- alg.unsafeCounter(WebhookHandlerResult)
  *   _   <- alg.add(ctr, 30L, invOk*)
  *   _   <- rt.advance(1.minute)
  *   s   <- rt.firing
  * yield ...
  * }}}
  */
trait TestAlertRuntime[F[_]]:
  /** Hand this to any test metric algebra (e.g. [[TestCounterAlgebra]]). */
  def recorder: MetricRecorder[F]
  def now: F[FiniteDuration]

  /** Moves the clock forward by `d`, running every evaluation tick in `(now, now + d]`. */
  def advance(d: FiniteDuration): F[Unit]

  /** `(alert id, severity)` of the rules firing for any group as of the last evaluation tick. */
  def firing: F[Set[(String, Severity)]]

  /** State of every instance evaluated so far. */
  def states: F[Map[InstanceKey, AlertState]]

  /** Instances currently firing or in no-data state. */
  def active: F[Map[InstanceKey, AlertState]]

  /** Every state change, oldest first. */
  def history: F[List[Transition]]

  /** The alert's signal value at the current time (including samples recorded at `now`); for debugging. */
  def value(alert: Alert): F[Option[Double]]

  /** Value of `signal` over `window` at the current time (including samples recorded at `now`). */
  def value(signal: Signal, window: FiniteDuration): F[Option[Double]]

  /** Value of `signal` over `window` for every group of `keys` where every leaf has base data in its window. */
  def values(signal: Signal, window: FiniteDuration, keys: List[String]): F[Map[Map[String, String], Double]]

object TestAlertRuntime:
  private final case class State(
      now: FiniteDuration,
      series: Evaluator.Series,
      rules: Map[InstanceKey, AlertState],
      history: Vector[Transition]
  )

  /** Fails with `IllegalArgumentException` on duplicate alert ids or a non-positive `evaluationInterval`. */
  def manual[F[_]: Sync](alerts: List[Alert], evaluationInterval: FiniteDuration = 1.minute): F[TestAlertRuntime[F]] =
    val dupes  = alerts.groupBy(_.id).collect { case (id, as) if as.size > 1 => id }
    val errors = List(
      Option.when(dupes.nonEmpty)(s"duplicate alert ids: ${dupes.mkString(", ")}"),
      Option.when(evaluationInterval <= Duration.Zero)(s"evaluationInterval must be positive, got $evaluationInterval")
    ).flatten
    if errors.nonEmpty then Sync[F].raiseError(IllegalArgumentException(errors.mkString("; ")))
    else
      val initial =
        (for a <- alerts; g <- a.expectedGroups.getOrElse(Nil); (sev, _) <- a.thresholds yield InstanceKey(a.id, sev, g) -> AlertState.Inactive).toMap
      Ref.of[F, State](State(Duration.Zero, Map.empty, initial, Vector.empty)).map(new Impl(alerts, evaluationInterval, _))

  private final class Impl[F[_]: Sync](alerts: List[Alert], interval: FiniteDuration, ref: Ref[F, State])
      extends TestAlertRuntime[F]:

    val recorder: MetricRecorder[F] = new:
      def now: F[FiniteDuration] = Impl.this.now
      def record(metric: String, labels: Map[String, String], delta: Double): F[Unit] = append(metric, labels, delta)

      // The metric's definition says whether samples are deltas or values, see `Evaluator`.
      def set(metric: String, labels: Map[String, String], value: Double): F[Unit] = append(metric, labels, value)

      private def append(metric: String, labels: Map[String, String], v: Double): F[Unit] =
        ref.update { s =>
          val key = SeriesKey(metric, labels)
          s.copy(series = s.series.updated(key, s.series.getOrElse(key, Vector.empty) :+ Sample(s.now, v)))
        }

    def now: F[FiniteDuration] = ref.get.map(_.now)

    def advance(d: FiniteDuration): F[Unit] =
      if d < Duration.Zero then Sync[F].raiseError(IllegalArgumentException(s"cannot move time backwards: $d"))
      else ref.update(s => ticks(s.now, s.now + d).foldLeft(s)(evaluate).copy(now = s.now + d))

    def firing: F[Set[(String, Severity)]] =
      ref.get.map(_.rules.iterator.collect { case (k, AlertState.Firing(_)) => (k.alertId, k.severity) }.toSet)

    def states: F[Map[InstanceKey, AlertState]] = ref.get.map(_.rules)

    def active: F[Map[InstanceKey, AlertState]] =
      ref.get.map(_.rules.filter {
        case (_, AlertState.Firing(_) | AlertState.NoData(_)) => true
        case _                                              => false
      })

    def history: F[List[Transition]] = ref.get.map(_.history.toList)

    def value(alert: Alert): F[Option[Double]] = value(alert.signal, alert.window)

    def value(signal: Signal, window: FiniteDuration): F[Option[Double]] =
      ref.get.map(s => Evaluator.signal(signal, s.series, window, s.now))

    def values(signal: Signal, window: FiniteDuration, keys: List[String]): F[Map[Map[String, String], Double]] =
      ref.get.map { s =>
        Evaluator.groupsWithData(signal, keys, s.series, window, s.now).toList.flatMap { g =>
          Evaluator.signal(signal, s.series, window, s.now, Group(keys, g)).map(g -> _)
        }.toMap
      }

    /** Multiples of the interval in `(from, to]`. */
    private def ticks(from: FiniteDuration, to: FiniteDuration): Iterator[FiniteDuration] =
      val step  = interval.toNanos
      val first = (from.toNanos / step + 1) * step
      Iterator.iterate(first)(_ + step).takeWhile(_ <= to.toNanos).map(_.nanos)

    private def evaluate(s: State, at: FiniteDuration): State =
      // Ticks are strictly after the time samples were recorded at, so every sample in `s.series` precedes `at`.
      alerts.foldLeft(s) { (st, alert) =>
        val keys   = alert.groupKeys
        val groups = (alert.expectedGroups.getOrElse(Nil) ++ Evaluator.observedGroups(alert.signal, keys, st.series, alert.window, at)).distinct
        val zeroed = alert.signal.isInstanceOf[Signal.Count[?]] && alert.onMissingData == OnMissingData.Default
        groups.foldLeft(st) { (st, g) =>
          val group   = Group(keys, g)
          val hasData = zeroed || Evaluator.hasData(alert, st.series, at, group)
          alert.thresholds.foldLeft(st) { case (st, (sev, threshold)) =>
            val key  = InstanceKey(alert.id, sev, g)
            val from = st.rules.getOrElse(key, AlertState.Inactive)
            val to =
              if hasData then next(from, Evaluator.condition(alert, threshold, st.series, at, group), alert.pendingFor, at)
              else missing(from, alert.onMissingData, sev, at)
            if to == from then st
            else
              st.copy(rules = st.rules.updated(key, to), history = st.history :+ Transition(at, alert.id, sev, from, to, g))
          }
        }
      }

    private def missing(cur: AlertState, on: OnMissingData, sev: Severity, at: FiniteDuration): AlertState = on match
      case OnMissingData.Default => cur
      case OnMissingData.Resolve => AlertState.Inactive
      case OnMissingData.ShowNoData | OnMissingData.NotifyNoData =>
        if sev != Severity.Critical then AlertState.Inactive
        else
          cur match
            case AlertState.NoData(_) => cur
            case _                    => AlertState.NoData(at)

    private def next(cur: AlertState, holds: Boolean, pendingFor: Option[FiniteDuration], at: FiniteDuration): AlertState =
      if !holds then AlertState.Inactive
      else
        val forDur = pendingFor.getOrElse(Duration.Zero)
        cur match
          case AlertState.Inactive | AlertState.NoData(_) =>
            if forDur <= Duration.Zero then AlertState.Firing(at) else AlertState.Pending(at)
          case AlertState.Pending(t0) => if at - t0 >= forDur then AlertState.Firing(at) else cur
          case AlertState.Firing(_)   => cur
