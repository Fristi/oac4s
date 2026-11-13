package oac4s.dashboards.grafana

import _root_.squants.time.Milliseconds
import oac4s.alerts.{Severity, Signal}
import oac4s.dashboards.*
import oac4s.filter.*

/** Dashboard over the `dashboards` test fixtures, used by the renderer and e2e suites. */
object HttpDashboard:
  val dashboard = Dashboard.unsafeFrom(
    uid = "http",
    title = "HTTP",
    tags = List("oac4s"),
    variables = List(Variable(EnvKey, multi = false, includeAll = false, defaults = List(Env.Prod)), Variable(TenantKey)),
    rows = List(
      Row(
        "Traffic",
        List(
          Widget.Stat("Requests/s", Series.rate(Requests)(Filter.All())),
          Widget.TimeSeries("By outcome", List(Series.rate(Requests)(Requests.route === Route.Home, Requests.outcome)), width = 18),
          Widget.forAlert(FailureRate.alert)
        )
      ),
      Row(
        "Latency",
        List(
          Widget.TimeSeries(
            "p99",
            List(Series.of(Signal.quantile(Latency)(0.99, Filter.All()))(Latency.route)),
            thresholds = List(Threshold.of(Latency)(Milliseconds(500), Severity.Warning), Threshold.of(Latency)(Milliseconds(2000)))
          ),
          Widget.heatmap(Latency)("Distribution")
        ),
        collapsed = true
      )
    )
  )
