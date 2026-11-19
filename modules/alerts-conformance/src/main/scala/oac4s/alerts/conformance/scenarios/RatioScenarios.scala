package oac4s.alerts.conformance.scenarios

import oac4s.{CounterDef, ValueKind}
import oac4s.alerts.*
import oac4s.alerts.conformance.{Feature, Instance, Scenario}
import oac4s.alerts.conformance.Step.*
import oac4s.filter.*
import scala.concurrent.duration.*

object RatioScenarios:
  /** No base: no value. Below `minEvents`: no value. Then warning, then both severities, then resolved. */
  object MinEvents:
    final val Id = "ratio_min_events"

    object Jobs extends CounterDef[Long](Scenario.metricPrefix(Id) + "jobs", ValueKind.LongKind):
      val result = label[Result]("result")
      val failure = label[Kind]("kind")

    val failureRate = Alert.Ratio.unsafeFrom(
      id = s"$Id-failure-rate",
      description = "job failure rate",
      signal = Signal.ratio(Jobs)(base = Filter.All(), subset = Jobs.result === Result.Failed),
      window = 1.minute,
      warning = Some(Percent(10)),
      critical = Percent(50),
      minEvents = Some(20)
    )

    private val ok        = List(Jobs.result := Result.Ok)
    private val fatal     = List(Jobs.result := Result.Failed, Jobs.failure := Kind.Fatal)
    private val transient = List(Jobs.result := Result.Failed, Jobs.failure := Kind.Transient)

    val scenario = Scenario(Id, "ratio respects minEvents and has no value without a base", List(failureRate), Set(Feature.Ratio, Feature.MinEvents))(
      emit(e => e.add(Jobs)(0L, ok*) *> e.add(Jobs)(0L, fatal*) *> e.add(Jobs)(0L, transient*)),
      Advance(20.seconds),
      hold(20.seconds)(),
      emit(_.add(Jobs)(5L, transient*)), // t=40: 100% failed, but only 5 events
      hold(20.seconds)(),
      emit(_.add(Jobs)(25L, ok*)), // t=60: 30 events, 16.7% failed
      expectWithin(10.seconds)(Instance.warning(failureRate)),
      emit(_.add(Jobs)(40L, fatal*)), // t=70: 70 events, 64% failed
      expectWithin(10.seconds)(Instance.warning(failureRate), Instance.critical(failureRate)),
      expectWithin(60.seconds)() // everything has left the window by t=130
    )

  val all: List[Scenario] = List(MinEvents.scenario)
