package oac4s.alerts.conformance

import cats.effect.IO
import cats.syntax.all.*
import oac4s.{
  Accepts, CounterAlgebra, CounterDef, GaugeAlgebra, GaugeDef, HistogramAlgebra, HistogramDef, LabelValue, UpDownCounterAlgebra,
  UpDownCounterDef
}
import oac4s.alerts.{Alert, Severity, Signal}
import scala.concurrent.duration.*

/** Observable state of one alert instance. Pending is deliberately not part of the contract: backends expose it
  * differently (or not at all).
  */
enum InstanceState:
  case Firing, NoData

/** One alert instance as a backend reports it: the rule (alert id and severity), the group it is for (the values of
  * the alert's grouping labels, empty when ungrouped) and its state.
  */
final case class Instance(
    alertId: String,
    severity: Severity,
    group: Map[String, String] = Map.empty,
    state: InstanceState = InstanceState.Firing
):
  override def toString: String =
    val g = if group.isEmpty then "" else group.toList.sorted.map((k, v) => s"$k=$v").mkString("{", ",", "}")
    s"$alertId/${severity.toString.toLowerCase}$g:${state.toString.toLowerCase}"

object Instance:
  def critical(alert: Alert, group: (String, String)*): Instance = Instance(alert.id, Severity.Critical, group.toMap)
  def warning(alert: Alert, group: (String, String)*): Instance  = Instance(alert.id, Severity.Warning, group.toMap)
  def noData(alert: Alert, group: (String, String)*): Instance   = Instance(alert.id, Severity.Critical, group.toMap, InstanceState.NoData)

/** How close a backend's signal value must be to the expected one. Prometheus extrapolates `increase()` to the edges
  * of the window, so absolute counts are only approximate there; fractions and measures are scale-invariant.
  */
enum Tolerance:
  case Absolute(delta: Double)
  case Relative(fraction: Double)

  def accepts(expected: Double, actual: Double): Boolean = this match
    case Absolute(d) => math.abs(expected - actual) <= d
    case Relative(f) => math.abs(expected - actual) <= f * math.abs(expected)

/** Records metrics into the backend under test, through the core algebras, so every backend sees the same
  * emissions. Instruments are created on each call; backends must tolerate that (OpenTelemetry deduplicates them).
  */
trait Emitter:
  val counters: CounterAlgebra[IO]
  val histograms: HistogramAlgebra[IO]
  val gauges: GaugeAlgebra[IO]
  val upDownCounters: UpDownCounterAlgebra[IO]

  final def add[A, B](d: CounterDef[A])(value: B, labels: LabelValue[d.type]*)(using Accepts[A, B]): IO[Unit] =
    Emitter.orFail(counters.counter(d)).flatMap(c => counters.add(c, value, labels*))

  final def record[A, B](d: HistogramDef[A])(values: Seq[B], labels: LabelValue[d.type]*)(using Accepts[A, B]): IO[Unit] =
    Emitter.orFail(histograms.histogram(d)).flatMap(h => values.traverse_(v => histograms.record(h, v, labels*)))

  final def setGauge[A, B](d: GaugeDef[A])(value: B, labels: LabelValue[d.type]*)(using Accepts[A, B]): IO[Unit] =
    Emitter.orFail(gauges.gauge(d)).flatMap(g => gauges.record(g, value, labels*))

  final def addUpDown[A, B](d: UpDownCounterDef[A])(delta: B, labels: LabelValue[d.type]*)(using Accepts[A, B]): IO[Unit] =
    Emitter.orFail(upDownCounters.upDownCounter(d)).flatMap(u => upDownCounters.add(u, delta, labels*))

object Emitter:
  /** Fails with `IllegalArgumentException` when the definition is invalid. */
  def orFail[A](created: Either[String, IO[A]]): IO[A] =
    created.fold(e => IO.raiseError(IllegalArgumentException(e)), identity)

/** One step of a scenario's timeline. Time only moves through [[Advance]], [[Expect]] and [[Hold]]. */
enum Step:
  /** Records metrics at the current time. Backends export them right away. */
  case Emit(run: Emitter => IO[Unit])

  /** Lets `d` pass. */
  case Advance(d: FiniteDuration)

  /** The backend reaches exactly `instances` within `within` (the reference evaluates tick by tick up to then).
    * Real backends get their own ingestion and evaluation lag on top.
    */
  case Expect(instances: Set[Instance], within: FiniteDuration)

  /** The backend reports exactly `instances` throughout the next `d`. */
  case Hold(instances: Set[Instance], d: FiniteDuration)

  /** The value of `signal` over `window` is `expected` (`None`: the signal has no value). */
  case ExpectValue(signal: Signal, window: FiniteDuration, expected: Option[Double], tolerance: Tolerance)

  /** The value of `signal` over `window` for every group of `by` where every leaf has base data is `expected`. */
  case ExpectValues(signal: Signal, window: FiniteDuration, by: List[Signal.GroupBy], expected: Map[Map[String, String], Double], tolerance: Tolerance)

object Step:
  def emit(run: Emitter => IO[Unit]): Step = Emit(run)
  def expect(instances: Instance*): Step   = Expect(instances.toSet, Duration.Zero)
  def expectWithin(within: FiniteDuration)(instances: Instance*): Step = Expect(instances.toSet, within)
  def hold(d: FiniteDuration)(instances: Instance*): Step = Hold(instances.toSet, d)

  def expectValue(signal: Signal, window: FiniteDuration, expected: Option[Double], tolerance: Tolerance = Tolerance.Absolute(1e-6)): Step =
    ExpectValue(signal, window, expected, tolerance)

  def expectValues(signal: Signal, window: FiniteDuration, tolerance: Tolerance, by: Signal.GroupBy*)(expected: (Map[String, String], Double)*): Step =
    ExpectValues(signal, window, by.toList, expected.toMap, tolerance)

/** A backend-neutral alerting scenario: alerts, a timeline of emissions and time steps, and the expected outcomes.
  *
  * Rules for scenario authors, so every backend can pass the same timeline:
  *   - metrics are defined per scenario and named `conformance.<id>.<name>`, so scenarios can run concurrently
  *     against one backend without seeing each other's data;
  *   - every label set gets a zero-valued baseline (`add(0)`, or one observation for histograms that then leaves the
  *     window) before the events that matter, since Prometheus' `increase()` needs a previous sample;
  *   - nothing is asserted while a histogram baseline is in the window: Prometheus never counts it (it is the first
  *     sample of its series), the testkit does;
  *   - gauges and up-down counters get a baseline value (`setGauge`, `addUpDown(0)`) before the window under test,
  *     so their series cover it;
  *   - a gauge value holds for at least one [[Scenario.Interval]] before it changes: OpenTelemetry exports only the
  *     last value per collection, the testkit sees every record;
  *   - `avgOverTime` is asserted with a relative tolerance, or over a window holding one value: Prometheus weights
  *     by sample, the testkit by time;
  *   - steps are multiples of the evaluation interval ([[Scenario.Interval]]);
  *   - values stay clear of thresholds: Prometheus extrapolates `increase()`, so a count of 5 can read as 5.4.
  *
  * The contract the scenarios encode: a group is missing when it has no events in the window, or for gauges and
  * up-down counters, before their first record (they never go missing again).
  */
final case class Scenario(
    id: String,
    description: String,
    alerts: List[Alert],
    features: Set[Feature],
    steps: List[Step]
):
  /** Prefix of the metric names this scenario may use. */
  def metricPrefix: String = Scenario.metricPrefix(id)

object Scenario:
  /** Evaluation interval every backend runs the scenarios with. */
  val Interval: FiniteDuration = 10.seconds

  def metricPrefix(id: String): String = s"conformance.$id."

  def apply(id: String, description: String, alerts: List[Alert], features: Set[Feature])(steps: Step*): Scenario =
    new Scenario(id, description, alerts, features, steps.toList)
