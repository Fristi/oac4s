package oac4s.alerts.conformance

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import munit.CatsEffectSuite
import oac4s.alerts.{Severity, Signal}
import oac4s.alerts.conformance.scenarios.{CountScenarios, ValueScenarios}
import scala.concurrent.duration.*

/** The catalog follows its own rules, and the harness actually catches divergences. */
class CatalogSuite extends CatsEffectSuite:
  test("scenario and alert ids are unique across the catalog"):
    val ids = Catalog.all.map(_.id)
    assertEquals(ids.diff(ids.distinct), Nil)
    val alertIds = Catalog.all.flatMap(_.alerts.map(_.id))
    assertEquals(alertIds.diff(alertIds.distinct), Nil)

  test("scenarios only alert on their own metrics"):
    for s <- Catalog.all; a <- s.alerts do
      for m <- a.signal.metrics do assert(m.name.startsWith(s.metricPrefix), s"${s.id}: ${a.id} uses ${m.name}")

  test("steps are multiples of the evaluation interval"):
    def aligned(d: FiniteDuration) = d.toMillis % Scenario.Interval.toMillis == 0
    for s <- Catalog.all; step <- s.steps do
      step match
        case Step.Advance(d)   => assert(aligned(d), s"${s.id}: $step")
        case Step.Expect(_, d) => assert(aligned(d), s"${s.id}: $step")
        case Step.Hold(_, d)   => assert(aligned(d), s"${s.id}: $step")
        case _                 => ()

  /** Reports a fixed set of instances and value, whatever happens. */
  private def stuck(firing: Set[Instance], v: Option[Double]): AlertBackend = new AlertBackend:
    def session(scenario: Scenario) = TestkitBackend.session(scenario).map { ref =>
      new Session:
        val counters   = ref.counters
        val histograms = ref.histograms
        val gauges     = ref.gauges
        val upDownCounters = ref.upDownCounters
        def flush                                      = ref.flush
        def advance(d: FiniteDuration)                 = ref.advance(d)
        def observe                                    = IO.pure(firing)
        def value(signal: Signal, window: FiniteDuration) = IO.pure(v)
        def values(signal: Signal, window: FiniteDuration, by: List[Signal.GroupBy]) = IO.pure(Map.empty)
        val settle                                     = ref.settle
        val pollEvery                                  = ref.pollEvery
    }

  test("a backend that never fires fails the scenarios expecting alerts"):
    val s = CountScenarios.Threshold.scenario
    ScenarioRunner.run(stuck(Set.empty, None), s).map { r =>
      assert(r.left.exists(_.contains("missing {count_threshold-fatal/critical:firing}")), r)
    }

  test("a backend reporting extra instances fails Hold"):
    val s     = CountScenarios.Threshold.scenario
    val extra = Instance("other", Severity.Critical)
    ScenarioRunner.run(stuck(Set(extra), None), s).map { r =>
      assert(r.left.exists(m => m.startsWith("step 3 (hold 20s)") && m.contains("unexpected {other/critical:firing}")), r)
    }

  test("wrong signal values are reported"):
    ScenarioRunner.run(stuck(Set.empty, Some(1.0)), ValueScenarios.Counter.scenario).map { r =>
      assert(r.left.exists(_.contains("expected value Some(40.0)")), r)
    }

  test("ignored gaps are not run"):
    class Gapped extends AlertConformanceSuite:
      def backend = Resource.pure(stuck(Set.empty, None))
      override def gaps = Map(Feature.Count -> "not supported")
    val names = (new Gapped).munitTests().map(t => t.name -> t.tags.exists(_ == munit.Ignore))
    assert(names.nonEmpty)
    val counted = names.filter(_._1.startsWith("count_threshold"))
    assertEquals(counted.map(_._2), List(true))
    assert(counted.head._1.contains("[gap: Count: not supported]"), counted)
