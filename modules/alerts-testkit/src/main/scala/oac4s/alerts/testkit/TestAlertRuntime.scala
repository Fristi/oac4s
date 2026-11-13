package oac4s.alerts.testkit

import cats.effect.kernel.{Ref, Sync}
import cats.syntax.all.*
import oac4s.alerts.{Alert, Severity}
import scala.concurrent.duration.*

/** Prometheus-style rule state of a single (alert, severity) rule. */
enum AlertState:
  case Inactive
  /** Condition has held since `since`, but not yet for the alert's `pendingFor`. */
  case Pending(since: FiniteDuration)
  /** Firing since `since`. */
  case Firing(since: FiniteDuration)

final case class Transition(at: FiniteDuration, alertId: String, severity: Severity, from: AlertState, to: AlertState)

/** Owns a manually advanced clock and evaluates alerts over samples recorded through [[recorder]].
  *
  * Time starts at 0 and only moves via [[advance]]. Rules are evaluated at every multiple of the evaluation
  * interval, mirroring Prometheus' rule evaluation loop. A sample recorded at the current time is first seen by
  * the next evaluation tick.
  *
  * {{{
  * for
  *   rt  <- TestAlertRuntime.manual[IO](alerts)
  *   alg  = TestCounterAlgebra[IO](rt.recorder)
  *   ctr <- alg.counter(WebhookHandlerResult)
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

  /** `(alert id, severity)` of the rules firing as of the last evaluation tick. */
  def firing: F[Set[(String, Severity)]]
  def states: F[Map[(String, Severity), AlertState]]

  /** Every state change, oldest first. */
  def history: F[List[Transition]]

  /** The alert's signal value at the current time (including samples recorded at `now`); for debugging. */
  def value(alert: Alert): F[Option[Double]]

object TestAlertRuntime:
  private type Rule = (String, Severity)

  private final case class State(
      now: FiniteDuration,
      series: Evaluator.Series,
      rules: Map[Rule, AlertState],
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
      val initial = alerts.flatMap(a => a.thresholds.map((sev, _) => (a.id, sev) -> AlertState.Inactive)).toMap
      Ref.of[F, State](State(Duration.Zero, Map.empty, initial, Vector.empty)).map(new Impl(alerts, evaluationInterval, _))

  private final class Impl[F[_]: Sync](alerts: List[Alert], interval: FiniteDuration, ref: Ref[F, State])
      extends TestAlertRuntime[F]:

    val recorder: MetricRecorder[F] = new:
      def now: F[FiniteDuration] = Impl.this.now
      def record(metric: String, labels: Map[String, String], delta: Double): F[Unit] =
        ref.update { s =>
          val key = SeriesKey(metric, labels)
          s.copy(series = s.series.updated(key, s.series.getOrElse(key, Vector.empty) :+ Sample(s.now, delta)))
        }

    def now: F[FiniteDuration] = ref.get.map(_.now)

    def advance(d: FiniteDuration): F[Unit] =
      if d < Duration.Zero then Sync[F].raiseError(IllegalArgumentException(s"cannot move time backwards: $d"))
      else ref.update(s => ticks(s.now, s.now + d).foldLeft(s)(evaluate).copy(now = s.now + d))

    def firing: F[Set[Rule]] =
      // Not `rules.collect`: on a Map, collecting into (id, severity) tuples would build a Map keyed by id and
      // collapse the warning/critical rules of the same alert.
      ref.get.map(_.rules.iterator.collect { case (r, AlertState.Firing(_)) => r }.toSet)

    def states: F[Map[Rule, AlertState]] = ref.get.map(_.rules)
    def history: F[List[Transition]]     = ref.get.map(_.history.toList)

    def value(alert: Alert): F[Option[Double]] =
      ref.get.map(s => Evaluator.signal(alert.signal, s.series, alert.window, s.now))

    /** Multiples of the interval in `(from, to]`. */
    private def ticks(from: FiniteDuration, to: FiniteDuration): Iterator[FiniteDuration] =
      val step  = interval.toNanos
      val first = (from.toNanos / step + 1) * step
      Iterator.iterate(first)(_ + step).takeWhile(_ <= to.toNanos).map(_.nanos)

    private def evaluate(s: State, at: FiniteDuration): State =
      // Ticks are strictly after the time samples were recorded at, so every sample in `s.series` precedes `at`.
      alerts.foldLeft(s) { (st, alert) =>
        alert.thresholds.foldLeft(st) { case (st, (sev, threshold)) =>
          val rule = (alert.id, sev)
          val from = st.rules(rule)
          val to   = next(from, Evaluator.condition(alert, threshold, st.series, at), alert.pendingFor, at)
          if to == from then st
          else st.copy(rules = st.rules.updated(rule, to), history = st.history :+ Transition(at, alert.id, sev, from, to))
        }
      }

    private def next(cur: AlertState, holds: Boolean, pendingFor: Option[FiniteDuration], at: FiniteDuration): AlertState =
      if !holds then AlertState.Inactive
      else
        val forDur = pendingFor.getOrElse(Duration.Zero)
        cur match
          case AlertState.Inactive    => if forDur <= Duration.Zero then AlertState.Firing(at) else AlertState.Pending(at)
          case AlertState.Pending(t0) => if at - t0 >= forDur then AlertState.Firing(at) else cur
          case AlertState.Firing(_)   => cur
