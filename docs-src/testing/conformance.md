# Conformance

The [testkit](/testing/testkit) claims to evaluate alerts the way Prometheus does. The `alertsConformance` module
checks that claim: a catalog of backend-neutral scenarios, each with alerts, a timeline of emissions and explicit
expectations, runs against the testkit and against every real backend. When they all pass the same expectations,
the testkit is right and the contract between oac4s and the backends holds.

```scala
libraryDependencies += "oac4s" %% "alertsconformance" % "@VERSION@" % Test
```

The module depends on `alertsTestkit`, cats-effect and munit-cats-effect.

## Scenarios

A `Scenario` is an id, a description, the alerts to install, the `Feature`s it exercises, and a list of `Step`s:

```scala mdoc:silent
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import oac4s.*
import oac4s.alerts.*
import oac4s.alerts.conformance.*
import oac4s.alerts.conformance.Step.*
import oac4s.filter.*
import scala.concurrent.duration.*

enum Result(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok     extends Result("ok")
  case Failed extends Result("failed")

object Retries:
  final val Id = "docs_retries"

  object Calls extends CounterDef[Long](Scenario.metricPrefix(Id) + "calls", ValueKind.LongKind):
    val result = label[Result]("result")

  val failures = Alert.Count.unsafeFrom(
    id          = s"$Id-failures",
    description = "failed calls",
    signal      = Signal.count(Calls)(Calls.result === Result.Failed),
    window      = 1.minute,
    warning     = Some(2),
    critical    = 10
  )

  private val ok     = List(Calls.result := Result.Ok)
  private val failed = List(Calls.result := Result.Failed)

  val scenario = Scenario(Id, "failed calls warn, then go critical, then resolve", List(failures), Set(Feature.Count))(
    emit(e => e.add(Calls)(0L, ok*) *> e.add(Calls)(0L, failed*)), // zero baseline for every label set
    Advance(20.seconds),
    hold(20.seconds)(),                                            // nothing fires on the baseline
    emit(_.add(Calls)(5L, failed*)),                               // t=40: 5 is above 2, below 10
    expectWithin(10.seconds)(Instance.warning(failures)),
    emit(_.add(Calls)(20L, failed*)),
    expectWithin(10.seconds)(Instance.warning(failures), Instance.critical(failures)),
    expectValue(Signal.count(Calls)(Filter.All()), 1.minute, Some(25), Tolerance.Relative(0.15)),
    expectWithin(70.seconds)()                                     // both batches leave the window
  )
```

The steps:

| Step | Meaning |
|---|---|
| `emit(e => ...)` / `Emit(run)` | Record metrics at the current time through the session's `Emitter` (`add`, `record`, `setGauge`, `addUpDown`), then flush |
| `Advance(d)` | Let `d` pass |
| `expect(instances*)` | The backend reports exactly these instances now (plus the backend's `settle`) |
| `expectWithin(d)(instances*)` / `Expect(set, d)` | ... within `d`; the runner polls every `pollEvery` |
| `hold(d)(instances*)` / `Hold(set, d)` | The backend reports exactly these instances throughout the next `d` |
| `expectValue(signal, window, expected, tolerance)` / `ExpectValue` | The signal's value; `None` means no value. Tolerance defaults to `Absolute(1e-6)` |
| `expectValues(signal, window, tolerance, by*)(group -> value, ...)` / `ExpectValues` | The value per group of `by`, for every group where each leaf has base data |

An `Instance` is what a backend reports: alert id, severity, group (the grouping labels' values, empty when
ungrouped) and `InstanceState.Firing` or `NoData`. Build them with `Instance.critical(alert, group*)`,
`Instance.warning(alert, group*)` and `Instance.noData(alert, group*)`, where `group` is `"key" -> "value"` pairs.
Pending is deliberately not part of the contract: backends expose it differently, or not at all.

`Tolerance.Absolute(delta)` and `Tolerance.Relative(fraction)` say how close a value must be. Use a relative
tolerance for counts, which Prometheus extrapolates; fractions and measures are scale-invariant and can be close
to exact.

## Running a scenario

`ScenarioRunner.run(backend, scenario)` runs the timeline and returns `Right(())`, or the first step that didn't
hold. `TestkitBackend` is the reference backend: the testkit on a manual clock, evaluating every
`Scenario.Interval` (10 seconds):

```scala mdoc
ScenarioRunner.run(TestkitBackend, Retries.scenario).unsafeRunSync()
```

A wrong expectation names the step, the time, and what was missing or unexpected:

```scala mdoc:silent
val wrong = Retries.scenario.copy(steps = Retries.scenario.steps.take(4) :+ expect(Instance.critical(Retries.failures)))
```

```scala mdoc
ScenarioRunner.run(TestkitBackend, wrong).unsafeRunSync()
```

## The catalog

`Catalog.all` holds every scenario, grouped by area: counts, ratios, histograms, timing (`pendingFor`), filters,
values, `groupBy`, max, missing data, composite expressions, gauges and up-down counters, and an end-to-end billing
scenario.

```scala mdoc
Catalog.all.size
Catalog.all.take(5).map(s => s"${s.id}: ${s.description}")
```

Each scenario lists the `Feature`s it exercises (`Count`, `Ratio`, `MinEvents`, `Quantile(q)`, `PendingFor`,
`GroupBy`, `OnMissing(option)`, `Arithmetic`, `Gauge`, ...). Parameterized features are compared by value, so a backend can declare, say, only `Feature.Quantile(0.999)` as a gap.

## The suites

A backend extends `AlertConformanceSuite` (a `CatsEffectSuite`) in its tests:

```scala
abstract class AlertConformanceSuite extends CatsEffectSuite:
  def backend: Resource[IO, AlertBackend]
  def gaps: Map[Feature, String] = Map.empty        // features this backend knowingly diverges on
  def unavailable: Option[String] = None            // Some(reason) skips every scenario
  def scenarios: List[Scenario] = Catalog.all
```

The suite acquires one backend, runs every scenario concurrently against it (so one container serves the whole
catalog), and reports one test per scenario. A scenario exercising a feature in `gaps` becomes an ignored test with
the reason in its name, `count_threshold: ... [gap: Count: not supported]`, so known divergences stay visible.
`munitIOTimeout` is 20 minutes.

Three suites ship today:

- **`TestkitConformanceSuite`** (`alertsConformance`): the reference. It must pass the whole catalog.

  ```scala
  class TestkitConformanceSuite extends AlertConformanceSuite:
    def backend: Resource[IO, AlertBackend] = Resource.pure(TestkitBackend)
  ```

- **`GrafanaConformanceSuite`** (`alertsGrafana`, needs Docker): one `grafana/otel-lgtm` container. Each scenario
  gets its own rule group, rendered with `GrafanaAlertRenderer` and provisioned over the HTTP API, and its own
  OpenTelemetry SDK exporting OTLP every few seconds. Metrics go through the otel4s algebras, so naming and label
  translation are tested too. Without Docker every scenario is skipped through `unavailable`.

  ```sh
  sbt "alertsGrafana/testOnly oac4s.alerts.grafana.GrafanaConformanceSuite"
  ```

- **`DatadogRenderConformanceSuite`** (`alertsDatadog`): offline for now. Every catalog alert must render to a
  monitor, except scenarios using a feature Datadog can't express (quantiles other than p50, p75, p90, p95, p99,
  and composites mixing time aggregations), which must be rejected. A live Datadog backend comes later.

## Adding a scenario

Scenarios must pass on every backend, so they follow rules that make the timeline unambiguous:

1. **Prefix the metrics** with `conformance.<id>.` (`Scenario.metricPrefix(id)`). Scenarios run concurrently
   against one backend and must not see each other's data. `CatalogSuite` checks this, and that scenario and alert
   ids are unique.
2. **Start every label set with a zero baseline** (`add(0)`, or one histogram observation that then leaves the
   window). Prometheus' `increase()` needs a previous sample. Don't assert anything while a histogram baseline is
   in the window: Prometheus never counts it (it is the first sample of its series), the testkit does.
3. **Give gauges and up-down counters a baseline value** (`setGauge`, `addUpDown(0)`) before the window under
   test, so their series cover it. Hold a gauge value for at least one `Scenario.Interval` before changing it:
   OpenTelemetry exports only the last value per collection.
4. **Keep values clear of thresholds.** Prometheus extrapolates `increase()`, so a count of 5 can read as 5.4. Put
   events well above or below a threshold, as `Retries` does with 5 against 2 and 10.
5. **Align steps to `Scenario.Interval`** (10s): every `Advance`, `Expect` and `Hold` duration is a multiple of it
   (also checked by `CatalogSuite`).
6. **Assert `avgOverTime` with a relative tolerance**, or over a window holding one value: Prometheus weights by
   sample, the testkit by time.
7. **List the features** the scenario exercises, so backends can mark gaps.

Then add the scenario to its area's `all` list in `oac4s.alerts.conformance.scenarios`, which `Catalog.all`
collects.

## Adding a backend

Implement `AlertBackend`: a `Resource` of a fresh, isolated `Session` per scenario, with the scenario's alerts
installed. A `Session` is an `Emitter` (the four core algebras that record into the backend) plus:

| Member | Purpose |
|---|---|
| `flush` | make everything emitted so far visible (e.g. an OTLP export) |
| `advance(d)` | let `d` pass: the reference moves its clock, real backends sleep |
| `observe` | instances currently firing or in no-data state |
| `value(signal, window)` | the signal's value now, computed the way the backend's alert queries compute it |
| `values(signal, window, by)` | the same per group |
| `settle` | extra time the backend may need to reflect a change (ingestion, evaluation, state propagation) |
| `pollEvery` | how often to re-check while waiting |

```scala mdoc:compile-only
import cats.effect.Resource
import oac4s.alerts.Signal

final class MyBackend extends AlertBackend:
  def session(scenario: Scenario): Resource[IO, Session] =
    Resource.eval(install(scenario.alerts)).map { _ =>
      new Session:
        val counters: CounterAlgebra[IO]             = ???  // e.g. Otel4sCounterAlgebra over an exporting SDK
        val histograms: HistogramAlgebra[IO]         = ???
        val gauges: GaugeAlgebra[IO]                 = ???
        val upDownCounters: UpDownCounterAlgebra[IO] = ???
        def flush: IO[Unit]                          = ???
        def advance(d: FiniteDuration): IO[Unit]     = IO.sleep(d)
        def observe: IO[Set[Instance]]               = ???  // the backend's alert API, mapped to Instance
        def value(signal: Signal, window: FiniteDuration): IO[Option[Double]] = ???
        def values(signal: Signal, window: FiniteDuration, by: List[Signal.GroupBy]): IO[Map[Map[String, String], Double]] = ???
        val settle: FiniteDuration    = 60.seconds
        val pollEvery: FiniteDuration = 2.seconds
    }

  private def install(alerts: List[Alert]): IO[Unit] = ???

class MyBackendConformanceSuite extends AlertConformanceSuite:
  def backend = Resource.pure(MyBackend())
  override def gaps = Map(Feature.Quantile(0.999) -> "only fixed percentiles")
```

`GrafanaBackend` in `modules/alerts-grafana/src/test` is the complete example: it provisions a rule group per
scenario, maps Grafana's `Alerting` / `NoData` states and `alert_id` / `severity` labels back to `Instance`s, and
answers `value` with instant queries through Grafana's data source proxy. Map the backend's evaluation interval to
`Scenario.Interval` so timings line up.
