package usercode

import oac4s.dashboards.*
import oac4s.filter.*

/** Outside the library package: unvalidated or mistyped values can't be built. */
class DashboardEncapsulationSuite extends munit.FunSuite:
  test("dashboards, series, thresholds and heatmaps only come from their factories"):
    assert(compileErrors("""new Dashboard("u", "t", Nil, Nil, Nil, None, null, None)""").nonEmpty)
    assert(compileErrors("""Dashboard("u", "t", Nil, Nil, Nil, None, null, None)""").nonEmpty)
    assert(compileErrors("""Series(null, Nil, None, Window.Auto, false)""").nonEmpty)
    assert(compileErrors("""Series.rate(Requests)(Filter.All()).copy(by = List(Latency.route))""").nonEmpty)
    assert(compileErrors("""Threshold(1.0, oac4s.alerts.Severity.Critical, None)""").nonEmpty)
    assert(compileErrors("""Widget.Heatmap("h", Latency, Requests.route === Route.Home, None, 12, 8, Set.empty)""").nonEmpty)
    assertNoDiff(compileErrors("""Widget.heatmap(Latency)("h", Latency.route === Route.Home)"""), "")
