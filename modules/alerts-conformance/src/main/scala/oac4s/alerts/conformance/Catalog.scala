package oac4s.alerts.conformance

import oac4s.alerts.conformance.scenarios.*

/** Every conformance scenario, grouped by area. */
object Catalog:
  val all: List[Scenario] =
    CountScenarios.all ++
      RatioScenarios.all ++
      HistogramScenarios.all ++
      TimingScenarios.all ++
      FilterScenarios.all ++
      ValueScenarios.all ++
      GroupByScenarios.all ++
      MaxScenarios.all ++
      MissingDataScenarios.all ++
      ExprScenarios.all ++
      LevelScenarios.all ++
      List(BillingScenario.scenario)
