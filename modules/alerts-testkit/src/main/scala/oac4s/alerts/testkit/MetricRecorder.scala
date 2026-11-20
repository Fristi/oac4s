package oac4s.alerts.testkit

import scala.concurrent.duration.FiniteDuration

/** Sample sink shared by all test metric algebras.
  *
  * Samples are stamped with the owning [[TestAlertRuntime]]'s current time. A recorder can observe the clock but
  * never move it: advancing time is solely the runtime's concern.
  */
trait MetricRecorder[F[_]]:
  def now: F[FiniteDuration]

  /** Records a change of `delta`: counter and up-down counter increments, histogram series. */
  def record(metric: String, labels: Map[String, String], delta: Double): F[Unit]

  /** Records the absolute `value` of a gauge. */
  def set(metric: String, labels: Map[String, String], value: Double): F[Unit]
