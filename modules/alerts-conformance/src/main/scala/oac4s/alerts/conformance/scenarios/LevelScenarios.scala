package oac4s.alerts.conformance.scenarios

import oac4s.{CounterDef, GaugeDef, UpDownCounterDef, ValueKind}
import oac4s.alerts.*
import oac4s.alerts.conformance.{Feature, Instance, Scenario, Tolerance}
import oac4s.alerts.conformance.Step.*
import oac4s.filter.*
import scala.concurrent.duration.*

/** Gauges and up-down counters: values rather than events. Unlike counts, alerts on them follow the value at once
  * (no waiting for the window to pass), and a series with a value never goes missing again.
  */
object LevelScenarios:
  private val W     = 1.minute
  private val Exact = Tolerance.Absolute(1e-9)
  private val Inv   = "handler" -> "Invoice"
  private val Ref   = "handler" -> "Refund"

  object Last:
    final val Id = "level_gauge_last"

    object Depth extends GaugeDef[Long](Scenario.metricPrefix(Id) + "depth", ValueKind.LongKind):
      val handler = label[Handler]("handler")

    val total = Alert.Level.unsafeFrom(
      id = s"$Id-total",
      description = "queue depth",
      signal = Signal.last(Depth)(Filter.All()),
      window = W,
      warning = Some(20L),
      critical = 50L
    )

    val perHandler = Alert.Level.unsafeFrom(
      id = s"$Id-per-handler",
      description = "queue depth per handler",
      signal = Signal.last(Depth)(Filter.All()),
      window = W,
      critical = 30L,
      groupBy = List(Depth.handler)
    )

    private val inv  = Depth.handler := Handler.Invoice
    private val ref  = Depth.handler := Handler.Refund
    private val last = Signal.last(Depth)(Filter.All())

    val scenario = Scenario(Id, "last value, summed across series; resolves as soon as it drops", List(total, perHandler),
      Set(Feature.Gauge, Feature.GroupBy))(
      emit(e => e.setGauge(Depth)(0L, inv) *> e.setGauge(Depth)(0L, ref)),
      hold(20.seconds)(),
      emit(_.setGauge(Depth)(25L, inv)),
      expectWithin(10.seconds)(Instance.warning(total)),
      expectValues(last, W, Exact, Depth.handler)(Map(Inv) -> 25.0, Map(Ref) -> 0.0),
      emit(_.setGauge(Depth)(35L, ref)),
      expectWithin(10.seconds)(Instance.warning(total), Instance.critical(total), Instance.critical(perHandler, Ref)),
      expectValue(last, W, Some(60), Exact),
      emit(e => e.setGauge(Depth)(0L, inv) *> e.setGauge(Depth)(0L, ref)),
      // A count would only drop once its events leave the window; a gauge drops on the next evaluation.
      expectWithin(10.seconds)()
    )

  object UpDown:
    final val Id = "level_updown_last"

    object InFlight extends UpDownCounterDef[Long](Scenario.metricPrefix(Id) + "in_flight", ValueKind.LongKind)

    val negative = Alert.Level.unsafeFrom(
      id = s"$Id-negative",
      description = "in-flight below zero",
      signal = Signal.last(InFlight)(Filter.All()),
      window = W,
      critical = 0L,
      comparator = Comparator.Below
    )

    private val last = Signal.last(InFlight)(Filter.All())

    val scenario = Scenario(Id, "up-down counters are the running sum of their amounts", List(negative),
      Set(Feature.UpDownCounter, Feature.ComparatorBelow))(
      emit(_.addUpDown(InFlight)(0L)),
      hold(20.seconds)(),
      emit(e => e.addUpDown(InFlight)(5L) *> e.addUpDown(InFlight)(1L)),
      expectValue(last, W, Some(6), Exact),
      Advance(10.seconds),
      emit(e => e.addUpDown(InFlight)(-1L) *> e.addUpDown(InFlight)(-8L)),
      expectWithin(10.seconds)(Instance.critical(negative)),
      expectValue(last, W, Some(-3), Exact),
      emit(_.addUpDown(InFlight)(3L)),
      expectWithin(10.seconds)()
    )

  object Window:
    final val Id = "level_gauge_window"

    object Temp extends GaugeDef[Double](Scenario.metricPrefix(Id) + "temp", ValueKind.DoubleKind.withUnit("Cel"))

    val hot = Alert.Level.unsafeFrom(
      id = s"$Id-hot",
      description = "peak temperature",
      signal = Signal.maxOverTime(Temp)(Filter.All()),
      window = W,
      critical = 80.0
    )

    val cold = Alert.Level.unsafeFrom(
      id = s"$Id-cold",
      description = "lowest temperature",
      signal = Signal.minOverTime(Temp)(Filter.All()),
      window = W,
      critical = 5.0,
      comparator = Comparator.Below
    )

    private val avg = Signal.avgOverTime(Temp)(Filter.All())
    private val max = Signal.maxOverTime(Temp)(Filter.All())
    private val min = Signal.minOverTime(Temp)(Filter.All())

    val scenario = Scenario(Id, "average, max and min within the window", List(hot, cold),
      Set(Feature.Gauge, Feature.LevelAvg, Feature.LevelExtrema, Feature.ComparatorBelow))(
      emit(_.setGauge(Temp)(10.0)),
      Advance(70.seconds),
      expectValue(avg, W, Some(10), Exact), // one value in the window
      emit(_.setGauge(Temp)(40.0)),         // t=70
      Advance(30.seconds),
      // Half the window at each value; Prometheus averages samples, the testkit time.
      expectValue(avg, W, Some(25), Tolerance.Relative(0.2)),
      expectValue(max, W, Some(40), Exact),
      expectValue(min, W, Some(10), Exact), // carried into the window
      emit(_.setGauge(Temp)(90.0)),
      expectWithin(10.seconds)(Instance.critical(hot)),
      emit(_.setGauge(Temp)(2.0)),
      expectWithin(10.seconds)(Instance.critical(hot), Instance.critical(cold)),
      emit(_.setGauge(Temp)(50.0)),
      // Both extremes leave the window a minute after they were replaced.
      expectWithin(70.seconds)()
    )

  object Absent:
    final val Id = "level_gauge_absent"

    object Never extends GaugeDef[Double](Scenario.metricPrefix(Id) + "never", ValueKind.DoubleKind)

    val alert = Alert.Level.unsafeFrom(
      id = s"$Id-alert",
      description = "gauge never reported",
      signal = Signal.last(Never)(Filter.All()),
      window = W,
      critical = 100.0,
      onMissingData = OnMissingData.NotifyNoData
    )

    val scenario = Scenario(Id, "a gauge has no data until recorded, then never goes missing", List(alert),
      Set(Feature.Gauge, Feature.AbsentSeries, Feature.OnMissing(OnMissingData.NotifyNoData)))(
      Advance(10.seconds),
      expect(Instance.noData(alert)),
      emit(_.setGauge(Never)(5.0)),
      expectWithin(10.seconds)(),
      // Longer than the window without another record: the last value is still exported.
      hold(90.seconds)()
    )

  object Expr:
    final val Id = "level_gauge_expr"

    object Used extends GaugeDef[Long](Scenario.metricPrefix(Id) + "used", ValueKind.LongKind):
      val region = label(ExprScenarios.RegionKey)

    object Capacity extends GaugeDef[Long](Scenario.metricPrefix(Id) + "capacity", ValueKind.LongKind):
      val region = label(ExprScenarios.RegionKey)

    private val utilization = Signal.last(Used)(Filter.All()) / Signal.last(Capacity)(Filter.All())

    val full = Alert.Expr.unsafeFrom(
      id = s"$Id-full",
      description = "utilization per region",
      signal = utilization,
      window = W,
      critical = 0.8,
      groupBy = List(ExprScenarios.RegionKey)
    )

    private def used(r: Region, n: Long)     = (e: oac4s.alerts.conformance.Emitter) => e.setGauge(Used)(n, Used.region := r)
    private def capacity(r: Region, n: Long) = (e: oac4s.alerts.conformance.Emitter) => e.setGauge(Capacity)(n, Capacity.region := r)

    val scenario = Scenario(Id, "a ratio of two gauges, matched on a shared key", List(full),
      Set(Feature.Gauge, Feature.Arithmetic, Feature.CrossMetric, Feature.ExprAlert, Feature.GroupBy))(
      emit(e => used(Region.Eu, 30)(e) *> used(Region.Us, 50)(e) *> capacity(Region.Eu, 100)(e) *> capacity(Region.Us, 100)(e)),
      hold(20.seconds)(),
      expectValues(utilization, W, Exact, ExprScenarios.RegionKey)(Map("region" -> "Eu") -> 0.3, Map("region" -> "Us") -> 0.5),
      emit(used(Region.Us, 90)),
      expectWithin(10.seconds)(Instance.critical(full, "region" -> "Us")),
      emit(used(Region.Us, 50)),
      expectWithin(10.seconds)()
    )

  object Mixed:
    final val Id = "level_mixed"

    object Backlog extends GaugeDef[Long](Scenario.metricPrefix(Id) + "backlog", ValueKind.LongKind)
    object Processed extends CounterDef[Long](Scenario.metricPrefix(Id) + "processed", ValueKind.LongKind)

    /** Backlog in units of the work done in the last window. */
    private val drain = Signal.last(Backlog)(Filter.All()) / Signal.count(Processed)(Filter.All())

    val slow = Alert.Expr.unsafeFrom(
      id = s"$Id-slow",
      description = "backlog takes more than a window to drain",
      signal = drain,
      window = W,
      critical = 1
    )

    val scenario = Scenario(Id, "a gauge divided by a count", List(slow),
      Set(Feature.Gauge, Feature.Count, Feature.Arithmetic, Feature.CrossMetric, Feature.ExprAlert, Feature.MixedTimeAggregation))(
      emit(e => e.add(Processed)(0L) *> e.setGauge(Backlog)(40L)),
      Advance(70.seconds),
      emit(_.add(Processed)(20L)), // t=70
      expectValue(drain, W, Some(2), Tolerance.Relative(0.25)),
      expectWithin(10.seconds)(Instance.critical(slow)),
      // Without processed events the count has no data, so the alert resolves.
      expectWithin(70.seconds)()
    )

  val all: List[Scenario] = List(Last.scenario, UpDown.scenario, Window.scenario, Absent.scenario, Expr.scenario, Mixed.scenario)
