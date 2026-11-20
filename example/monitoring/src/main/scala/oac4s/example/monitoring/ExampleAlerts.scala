package oac4s.example.monitoring

import _root_.squants.energy.Kilowatts
import _root_.squants.thermal.Celsius
import _root_.squants.time.{Milliseconds, Seconds}
import oac4s.alerts.*
import oac4s.example.metrics.*
import oac4s.filter.*
import scala.concurrent.duration.*

object ExampleAlerts:
  def p99Latency(route: Route): Alert.Measure =
    Alert.Measure.unsafeFrom(
      id = s"http-p99-${route.toString.toLowerCase}",
      description = s"${route.labelValue} p99 latency",
      signal = Signal.quantile(HttpRequestDuration)(0.99, HttpRequestDuration.route === route),
      window = 5.minutes,
      warning = Some(Milliseconds(250)),
      critical = Seconds(1),
      minEvents = Some(10)
    )

  val generatorPower: Alert.Measure =
    Alert.Measure.unsafeFrom(
      id = "generator-power-p95",
      description = "Generator p95 power output",
      signal = Signal.quantile(GeneratorPower)(0.95, Filter.All()),
      window = 5.minutes,
      warning = Some(Kilowatts(100)),
      critical = Kilowatts(110),
      minEvents = Some(10)
    )

  /** Slowest request per route over 30 minutes, like Datadog's `max(last_30m):max:... by {route} > 1`. Thresholds
    * are bucket bounds; a route that stops serving requests resolves.
    */
  val slowestRequest: Alert.Measure =
    Alert.Measure.unsafeFrom(
      id = "http-max-latency",
      description = "Slowest request per route",
      signal = Signal.max(HttpRequestDuration)(Filter.All()),
      window = 30.minutes,
      warning = Some(Milliseconds(500)),
      critical = Seconds(1),
      groupBy = List(HttpRequestDuration.route),
      onMissingData = OnMissingData.Resolve
    )

  /** Mails waiting per mailbox right now: an up-down counter, so it drops as soon as mails are processed. */
  val unprocessedMails: Alert.Level =
    Alert.Level.unsafeFrom(
      id = "mail-unprocessed",
      description = "Unprocessed mails per mailbox",
      signal = Signal.last(UnprocessedMails)(Filter.All()),
      window = 5.minutes,
      warning = Some(50L),
      critical = 200L,
      groupBy = List(UnprocessedMails.mailbox)
    )

  /** Hottest any generator got in the last 5 minutes. */
  val generatorOverheating: Alert.Level =
    Alert.Level.unsafeFrom(
      id = "generator-overheating",
      description = "Generator peak temperature",
      signal = Signal.maxOverTime(GeneratorTemperature)(Filter.All()),
      window = 5.minutes,
      warning = Some(Celsius(80)),
      critical = Celsius(95),
      groupBy = List(GeneratorTemperature.generator)
    )

  val all: List[Alert] = Route.values.toList.map(p99Latency) ++ List(slowestRequest, generatorPower, generatorOverheating, unprocessedMails)
