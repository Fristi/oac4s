package oac4s.example.monitoring

import oac4s.alerts.{Severity, Signal}
import oac4s.dashboards.*
import oac4s.example.metrics.*
import oac4s.filter.*

object ExampleDashboard:
  private val latencyAlert = ExampleAlerts.p99Latency(Route.Generator)

  val dashboard: Dashboard = Dashboard.unsafeFrom(
    uid = "oac4s-example",
    title = "oac4s example",
    tags = List("oac4s"),
    rows = List(
      Row(
        "HTTP",
        List(
          Widget.Stat("Requests/s", Series.rate(HttpRequestDuration)(Filter.All())),
          Widget.TimeSeries("Requests/s by route", List(Series.rate(HttpRequestDuration)(Filter.All(), HttpRequestDuration.route, HttpRequestDuration.status)), width = 18),
          Widget.TimeSeries(
            "p99 latency by route",
            List(Series.of(Signal.quantile(HttpRequestDuration)(0.99, Filter.All()))(HttpRequestDuration.route)),
            thresholds = latencyAlert.thresholds.map((sev, t) => Threshold.raw(t, sev))
          ),
          Widget.heatmap(HttpRequestDuration)("Latency distribution")
        )
      ),
      Row(
        "Generators",
        List(
          Widget.forAlert(ExampleAlerts.generatorPower),
          Widget.TimeSeries(
            "Median power by generator",
            List(Series.of(Signal.quantile(GeneratorPower)(0.5, Filter.All()))(GeneratorPower.generator))
          ),
          Widget.heatmap(GeneratorPower)("Power distribution", width = 24)
        )
      ),
      Row(
        "Mail",
        List(
          Widget.TimeSeries("Unprocessed mails/s by mailbox", List(Series.rate(UnprocessedMails)(Filter.All(), UnprocessedMails.mailbox))),
          Widget.forAlert(ExampleAlerts.unprocessedMails)
        )
      )
    )
  )
