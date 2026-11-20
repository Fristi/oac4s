package oac4s.alerts.conformance.scenarios

import cats.syntax.all.*
import oac4s.{Buckets, CounterDef, HistogramDef, LabelKey, ValueKind}
import oac4s.alerts.*
import oac4s.alerts.conformance.{Feature, Instance, Scenario, Tolerance}
import oac4s.alerts.conformance.Step.*
import oac4s.filter.*
import scala.concurrent.duration.*

/** Composite signals: arithmetic, functions, rates, time shifts and cross-metric matching. */
object ExprScenarios:
  private val W = 1.minute

  /** Counts only approximately match on Prometheus, which extrapolates `increase()`. */
  private val ApproxCount = Tolerance.Relative(0.15)
  private val Close       = Tolerance.Absolute(0.01)

  /** Shared by the cross-metric scenarios' metrics. */
  val RegionKey: LabelKey[Region] = LabelKey[Region]("region")

  object Arithmetic:
    final val Id = "expr_arithmetic"

    object Jobs extends CounterDef[Long](Scenario.metricPrefix(Id) + "jobs", ValueKind.LongKind):
      val result  = label[Result]("result")
      val failure = label[Kind]("kind")

    private val ok        = List(Jobs.result := Result.Ok)
    private val fatal     = List(Jobs.result := Result.Failed, Jobs.failure := Kind.Fatal)
    private val transient = List(Jobs.result := Result.Failed, Jobs.failure := Kind.Transient)

    private val all     = Signal.count(Jobs)(Filter.All())
    private val okJobs  = Signal.count(Jobs)(Jobs.result === Result.Ok)
    private val failed  = Signal.count(Jobs)(Jobs.result === Result.Failed)
    private val rate    = Signal.ratio(Jobs)(base = Filter.All(), subset = Jobs.result === Result.Failed)
    // Never emitted: no series.
    private val absent  = Signal.count(Jobs)(Jobs.result === Result.Ok && Jobs.failure === Kind.Fatal)

    val scenario = Scenario(
      Id,
      "arithmetic, scalar functions, orZero and rates over one metric",
      Nil,
      Set(Feature.Count, Feature.Ratio, Feature.Arithmetic, Feature.ScalarFn, Feature.OrZero, Feature.PerUnit, Feature.AbsentSeries)
    )(
      emit(e => e.add(Jobs)(0L, ok*) *> e.add(Jobs)(0L, fatal*) *> e.add(Jobs)(0L, transient*)),
      Advance(70.seconds),
      emit(e => e.add(Jobs)(30L, ok*) *> e.add(Jobs)(6L, fatal*) *> e.add(Jobs)(4L, transient*)),
      Advance(10.seconds),
      expectValue(okJobs - failed, W, Some(20), ApproxCount),
      expectValue(okJobs + failed, W, Some(40), ApproxCount),
      expectValue(all / 4, W, Some(10), ApproxCount),
      expectValue(rate * 100, W, Some(25), Tolerance.Absolute(1)),
      expectValue((failed - okJobs).abs, W, Some(20), ApproxCount),
      expectValue(all.clampMax(15), W, Some(15), Close),
      expectValue(failed.clampMin(100), W, Some(100), Close),
      expectValue((rate * 1000).log10, W, Some(math.log10(250)), Close),
      expectValue((rate * 1024).log2, W, Some(8), Close),
      // An absent leaf has no value inside a composite, unless defaulted to zero.
      expectValue(absent + 1, W, None, Close),
      expectValue(absent.orZero + 1, W, Some(1), Close),
      expectValue(all / absent, W, None, Close),
      expectValue(Signal.perMinute(all), W, Some(40), ApproxCount),
      expectValue(Signal.perSecond(all), W, Some(40.0 / 60), ApproxCount)
    )

  /** A burst, then the same window shifted back to it. */
  object Shift:
    final val Id = "expr_shift"

    object Jobs extends CounterDef[Long](Scenario.metricPrefix(Id) + "jobs", ValueKind.LongKind):
      val result = label[Result]("result")

    private val ok  = List(Jobs.result := Result.Ok)
    private val all = Signal.count(Jobs)(Filter.All())

    val scenario = Scenario(Id, "time-shifted signals", Nil, Set(Feature.Count, Feature.Arithmetic, Feature.TimeShift))(
      emit(_.add(Jobs)(0L, ok*)),
      Advance(70.seconds),
      emit(_.add(Jobs)(30L, ok*)), // t=70
      Advance(10.seconds),
      expectValue(all, W, Some(30), ApproxCount),
      Advance(60.seconds), // t=140: the burst is a minute back
      expectValue(all, W, Some(0), Tolerance.Absolute(0.5)),
      expectValue(all.shifted(1.minute), W, Some(30), ApproxCount),
      expectValue(all - all.shifted(1.minute), W, Some(-30), ApproxCount)
    )

  /** Two metrics sharing the `region` key: bytes per request, per region. */
  object CrossMetric:
    final val Id = "expr_cross_metric"

    object Requests extends CounterDef[Long](Scenario.metricPrefix(Id) + "requests", ValueKind.LongKind):
      val region = label(RegionKey)

    object Payload
        extends HistogramDef[Double](Scenario.metricPrefix(Id) + "payload", Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("By"))(10.0, 100.0, 1000.0)):
      val region = label(RegionKey)

    private val perRequest = Signal.sum(Payload)(Filter.All()) / Signal.count(Requests)(Filter.All())

    val scenario = Scenario(
      Id,
      "histogram sum over a counter, matched by a shared label key",
      Nil,
      Set(Feature.Count, Feature.HistogramSum, Feature.Arithmetic, Feature.CrossMetric, Feature.GroupBy)
    )(
      emit(e =>
        Region.values.toList.traverse_(r => e.add(Requests)(0L, Requests.region := r)) *>
          List(Region.Eu, Region.Us).traverse_(r => e.record(Payload)(List(1.0), Payload.region := r))
      ),
      Advance(70.seconds), // the histogram baseline has left the window
      emit(e =>
        e.add(Requests)(10L, Requests.region := Region.Eu) *> e.record(Payload)(List.fill(10)(100.0), Payload.region := Region.Eu) *>
          e.add(Requests)(20L, Requests.region := Region.Us) *> e.record(Payload)(List.fill(20)(50.0), Payload.region := Region.Us) *>
          e.add(Requests)(5L, Requests.region := Region.Apac) // no payload: no value for Apac
      ),
      Advance(10.seconds),
      expectValue(Signal.sum(Payload)(Filter.All()), W, Some(2000), ApproxCount),
      expectValues(perRequest, W, ApproxCount, RegionKey)(Map("region" -> "Eu") -> 100.0, Map("region" -> "Us") -> 50.0)
    )

  /** Errors per request across two metrics, per region. Errors default to zero, so a region with requests but no
    * error series has data (and a value of 0), while a region without requests is missing.
    */
  object GroupedAlert:
    final val Id = "expr_grouped_alert"

    object Requests extends CounterDef[Long](Scenario.metricPrefix(Id) + "requests", ValueKind.LongKind):
      val region = label(RegionKey)

    object Errors extends CounterDef[Long](Scenario.metricPrefix(Id) + "errors", ValueKind.LongKind):
      val region = label(RegionKey)

    val errorRate = Alert.Expr.unsafeFrom(
      id = s"$Id-error-rate",
      description = "errors per request",
      signal = Signal.count(Errors)(Filter.All()).orZero / Signal.count(Requests)(Filter.All()),
      window = W,
      critical = 0.5,
      groupBy = List(RegionKey),
      onMissingData = OnMissingData.NotifyNoData
    )

    private val Eu   = "region" -> "Eu"
    private val Us   = "region" -> "Us"
    private val Apac = "region" -> "Apac"

    private val allMissing = List(Instance.noData(errorRate, Eu), Instance.noData(errorRate, Us), Instance.noData(errorRate, Apac))
    private val firing     = List(Instance.critical(errorRate, Eu), Instance.noData(errorRate, Apac))

    val scenario = Scenario(
      Id,
      "alert on a cross-metric expression, grouped by a shared key",
      List(errorRate),
      Set(Feature.Count, Feature.Arithmetic, Feature.CrossMetric, Feature.OrZero, Feature.GroupBy, Feature.ExprAlert,
        Feature.OnMissing(OnMissingData.NotifyNoData))
    )(
      // Us never gets an error series, Apac never reports at all.
      emit(e =>
        e.add(Requests)(0L, Requests.region := Region.Eu) *> e.add(Requests)(0L, Requests.region := Region.Us) *>
          e.add(Errors)(0L, Errors.region := Region.Eu)
      ),
      Advance(10.seconds),
      expect(allMissing*),
      emit(e =>
        e.add(Requests)(20L, Requests.region := Region.Eu) *> e.add(Errors)(15L, Errors.region := Region.Eu) *>
          e.add(Requests)(20L, Requests.region := Region.Us)
      ), // t=10: Eu 75% errors, Us 0%
      expectWithin(10.seconds)(firing*),
      hold(20.seconds)(firing*),
      expectWithin(60.seconds)(allMissing*) // everything has left the window by t=80
    )

  val all: List[Scenario] = List(Arithmetic.scenario, Shift.scenario, CrossMetric.scenario, GroupedAlert.scenario)
