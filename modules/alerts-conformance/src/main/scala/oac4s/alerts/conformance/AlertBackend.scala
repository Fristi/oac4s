package oac4s.alerts.conformance

import cats.effect.{IO, Resource}
import oac4s.alerts.Signal
import scala.concurrent.duration.FiniteDuration

/** A backend under test: renders and installs a scenario's alerts, takes its emissions and reports what fires. */
trait AlertBackend:
  /** A fresh, isolated session with `scenario`'s alerts installed. */
  def session(scenario: Scenario): Resource[IO, Session]

/** One scenario running against a backend. */
trait Session extends Emitter:
  /** Makes everything emitted so far visible to the backend (e.g. an OTLP export). */
  def flush: IO[Unit]

  /** Lets `d` pass: the reference moves its manual clock, real backends sleep. */
  def advance(d: FiniteDuration): IO[Unit]

  /** Instances currently firing or in no-data state. */
  def observe: IO[Set[Instance]]

  /** Value of `signal` over `window` now, computed the way the backend's alert queries compute it. */
  def value(signal: Signal, window: FiniteDuration): IO[Option[Double]]

  /** Value of `signal` over `window` for every group of `by` where every leaf of the signal has base events. */
  def values(signal: Signal, window: FiniteDuration, by: List[Signal.GroupBy]): IO[Map[Map[String, String], Double]]

  /** Extra time a real backend may need to reflect a change (ingestion, evaluation, state propagation). */
  def settle: FiniteDuration

  /** How often to re-check while waiting. */
  def pollEvery: FiniteDuration
