package oac4s.alerts.conformance.scenarios

import cats.syntax.all.*
import oac4s.{Buckets, CounterDef, HistogramDef, ValueKind}
import oac4s.alerts.*
import oac4s.alerts.conformance.{Feature, Instance, Scenario, Tolerance}
import oac4s.alerts.conformance.Step.*
import oac4s.filter.*
import scala.concurrent.duration.*

/** One alert instance per group. */
object GroupByScenarios:
  private val W   = 1.minute
  private val Inv = "handler" -> "Invoice"
  private val Ref = "handler" -> "Refund"

  /** Counts per group; under `Default` every expected group counts, including ones that never reported. */
  object Counts:
    final val Id = "group_count"

    object Calls extends CounterDef[Long](Scenario.metricPrefix(Id) + "calls", ValueKind.LongKind):
      val region = label[Region]("region")
      val result = label[Result]("result")

    val failures = Alert.Count.unsafeFrom(
      id = s"$Id-failures",
      description = "failures per region",
      signal = Signal.count(Calls)(Calls.result === Result.Failed),
      window = W,
      critical = 5,
      groupBy = List(Calls.region)
    )

    val silent = Alert.Count.unsafeFrom(
      id = s"$Id-silent",
      description = "region without calls",
      signal = Signal.count(Calls)(Filter.All()),
      window = W,
      critical = 1,
      comparator = Comparator.Below,
      groupBy = List(Calls.region)
    )

    private val Eu   = "region" -> "Eu"
    private val Us   = "region" -> "Us"
    private val Apac = "region" -> "Apac"

    private val euFailed = List(Calls.region := Region.Eu, Calls.result := Result.Failed)
    private val usFailed = List(Calls.region := Region.Us, Calls.result := Result.Failed)

    val scenario = Scenario(Id, "counts per group, zero for expected groups without events", List(failures, silent), Set(Feature.Count, Feature.GroupBy, Feature.ComparatorBelow))(
      // Apac never reports: it has no series at all.
      emit(e => e.add(Calls)(0L, euFailed*) *> e.add(Calls)(0L, usFailed*)),
      Advance(10.seconds),
      expect(Instance.critical(silent, Eu), Instance.critical(silent, Us), Instance.critical(silent, Apac)),
      emit(_.add(Calls)(8L, euFailed*)),
      expectWithin(10.seconds)(Instance.critical(failures, Eu), Instance.critical(silent, Us), Instance.critical(silent, Apac)),
      hold(20.seconds)(Instance.critical(failures, Eu), Instance.critical(silent, Us), Instance.critical(silent, Apac)),
      emit(_.add(Calls)(2L, usFailed*)), // below the failure threshold, but no longer silent
      expectWithin(10.seconds)(Instance.critical(failures, Eu), Instance.critical(silent, Apac)),
      expectValues(Signal.count(Calls)(Calls.result === Result.Failed), W, Tolerance.Relative(0.15), Calls.region)(Map(Eu) -> 8, Map(Us) -> 2)
    )

  /** Ratios and quantiles per group, each with its own severity. */
  object Fractions:
    final val Id = "group_ratio"

    object Calls extends CounterDef[Long](Scenario.metricPrefix(Id) + "calls", ValueKind.LongKind):
      val handler = label[Handler]("handler")
      val result  = label[Result]("result")

    object Latency
        extends HistogramDef[Double](Scenario.metricPrefix(Id) + "latency", Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("s"))(0.1, 0.3, 1.0)):
      val handler = label[Handler]("handler")

    val failureRate = Alert.Ratio.unsafeFrom(
      id = s"$Id-failure-rate",
      description = "failure rate per handler",
      signal = Signal.ratio(Calls)(base = Filter.All(), subset = Calls.result === Result.Failed),
      window = W,
      warning = Some(Percent(10)),
      critical = Percent(50),
      minEvents = Some(10),
      groupBy = List(Calls.handler)
    )

    val p90 = Alert.Measure.unsafeFrom(
      id = s"$Id-p90",
      description = "p90 latency per handler",
      signal = Signal.quantile(Latency)(0.9, Filter.All()),
      window = W,
      critical = 0.2,
      groupBy = List(Latency.handler)
    )

    private def calls(h: Handler, r: Result) = List(Calls.handler := h, Calls.result := r)
    private val pairs = for h <- Handler.values.toList; r <- Result.values.toList yield calls(h, r)

    val scenario = Scenario(Id, "ratio and quantile per group", List(failureRate, p90), Set(Feature.Ratio, Feature.MinEvents, Feature.Quantile(0.9), Feature.GroupBy))(
      emit(e => pairs.traverse_(l => e.add(Calls)(0L, l*)) *>
        e.record(Latency)(List(0.05), Latency.handler := Handler.Invoice) *> e.record(Latency)(List(0.05), Latency.handler := Handler.Refund)),
      Advance(70.seconds), // the latency baseline has left the window
      emit { e =>
        // Invoice: 25% failed -> warning. Refund: 75% failed -> both. Refund is slow.
        e.add(Calls)(15L, calls(Handler.Invoice, Result.Ok)*) *> e.add(Calls)(5L, calls(Handler.Invoice, Result.Failed)*) *>
          e.add(Calls)(5L, calls(Handler.Refund, Result.Ok)*) *> e.add(Calls)(15L, calls(Handler.Refund, Result.Failed)*) *>
          e.record(Latency)(List.fill(10)(0.05), Latency.handler := Handler.Invoice) *>
          e.record(Latency)(List.fill(10)(0.8), Latency.handler := Handler.Refund)
      },
      expectWithin(10.seconds)(
        Instance.warning(failureRate, Inv),
        Instance.warning(failureRate, Ref),
        Instance.critical(failureRate, Ref),
        Instance.critical(p90, Ref)
      ),
      expectValues(Signal.ratio(Calls)(base = Filter.All(), subset = Calls.result === Result.Failed), W, Tolerance.Absolute(0.01), Calls.handler)(
        Map(Inv) -> 0.25,
        Map(Ref) -> 0.75
      ),
      expectValues(Signal.quantile(Latency)(0.9, Filter.All()), W, Tolerance.Absolute(0.01), Latency.handler)(
        Map(Inv) -> 0.09, // 9 of 10 into (0, 0.1]
        Map(Ref) -> 0.93  // 9 of 10 into (0.3, 1]
      )
    )

  /** Counts per value of an open label: groups exist once they report. The dotted key is stored as `pool_name`. */
  object Open:
    final val Id = "group_open"

    object Gcs extends CounterDef[Long](Scenario.metricPrefix(Id) + "gcs", ValueKind.LongKind):
      val pool = label[String]("pool.name")

    val frequent = Alert.Count.unsafeFrom(
      id = s"$Id-frequent",
      description = "collections per pool",
      signal = Signal.count(Gcs)(Filter.All()),
      window = W,
      critical = 5,
      groupBy = List(Gcs.pool)
    )

    private val Eden = "pool.name" -> "G1 Eden Space"
    private val Old  = "pool.name" -> "G1 Old Gen"

    val scenario = Scenario(Id, "counts per value of an open label", List(frequent), Set(Feature.Count, Feature.GroupBy, Feature.OpenGroupBy))(
      emit(e => e.add(Gcs)(0L, Gcs.pool := Eden._2) *> e.add(Gcs)(0L, Gcs.pool := Old._2)),
      Advance(10.seconds),
      expect(),
      emit(e => e.add(Gcs)(8L, Gcs.pool := Eden._2) *> e.add(Gcs)(2L, Gcs.pool := Old._2)),
      expectWithin(10.seconds)(Instance.critical(frequent, Eden)),
      hold(20.seconds)(Instance.critical(frequent, Eden)),
      expectValues(Signal.count(Gcs)(Gcs.pool === Eden._2), W, Tolerance.Relative(0.15), Gcs.pool)(Map(Eden) -> 8)
    )

  val all: List[Scenario] = List(Counts.scenario, Fractions.scenario, Open.scenario)
