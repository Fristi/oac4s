package oac4s.alerts.conformance

import cats.effect.{IO, Resource}
import oac4s.alerts.Signal
import oac4s.alerts.testkit.{
  AlertState, TestAlertRuntime, TestCounterAlgebra, TestGaugeAlgebra, TestHistogramAlgebra, TestUpDownCounterAlgebra
}
import scala.concurrent.duration.*

/** The reference backend: the in-memory testkit on a manual clock, evaluating every [[Scenario.Interval]]. */
object TestkitBackend extends AlertBackend:
  def session(scenario: Scenario): Resource[IO, Session] =
    Resource.eval(TestAlertRuntime.manual[IO](scenario.alerts, Scenario.Interval)).map { rt =>
      new Session:
        val counters   = TestCounterAlgebra[IO](rt.recorder)
        val histograms = TestHistogramAlgebra[IO](rt.recorder)
        val gauges     = TestGaugeAlgebra[IO](rt.recorder)
        val upDownCounters = TestUpDownCounterAlgebra[IO](rt.recorder)
        def flush: IO[Unit]                      = IO.unit
        def advance(d: FiniteDuration): IO[Unit] = rt.advance(d)
        def observe: IO[Set[Instance]] =
          rt.active.map(_.iterator.map {
            case (k, AlertState.NoData(_)) => Instance(k.alertId, k.severity, k.group, InstanceState.NoData)
            case (k, _)                    => Instance(k.alertId, k.severity, k.group, InstanceState.Firing)
          }.toSet)
        def value(signal: Signal, window: FiniteDuration): IO[Option[Double]] = rt.value(signal, window)
        def values(signal: Signal, window: FiniteDuration, by: List[Signal.GroupBy]) = rt.values(signal, window, by.map(Signal.key))
        val settle: FiniteDuration    = Duration.Zero
        val pollEvery: FiniteDuration = Scenario.Interval
    }
