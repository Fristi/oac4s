package oac4s.alerts.conformance.scenarios

import oac4s.{CounterDef, ValueKind}
import oac4s.alerts.*
import oac4s.alerts.conformance.{Feature, Instance, Scenario}
import oac4s.alerts.conformance.Step.*
import oac4s.filter.*
import scala.concurrent.duration.*

object TimingScenarios:
  /** Pending until `pendingFor` has elapsed, then firing, then resolved. */
  object PendingFor:
    final val Id = "pending_for"

    object Jobs extends CounterDef[Long](Scenario.metricPrefix(Id) + "jobs", ValueKind.LongKind):
      val result = label[Result]("result")

    val sustained = Alert.Count.unsafeFrom(
      id = s"$Id-sustained",
      description = "failures for a while",
      signal = Signal.count(Jobs)(Jobs.result === Result.Failed),
      window = 1.minute,
      critical = 0,
      pendingFor = Some(30.seconds)
    )

    private val failed = List(Jobs.result := Result.Failed)

    val scenario = Scenario(Id, "pendingFor delays firing until the condition has held long enough", List(sustained), Set(Feature.Count, Feature.PendingFor))(
      emit(_.add(Jobs)(0L, failed*)),
      Advance(20.seconds),
      emit(_.add(Jobs)(2L, failed*)), // t=20: condition holds from the t=30 tick on
      hold(20.seconds)(),             // still pending
      expectWithin(30.seconds)(Instance.critical(sustained)), // fires at t=60
      expectWithin(30.seconds)()      // resolves at t=80, when the failures leave the window
    )

  /** A condition that holds for less than `pendingFor` never fires. */
  object Spike:
    final val Id = "pending_spike"

    object Jobs extends CounterDef[Long](Scenario.metricPrefix(Id) + "jobs", ValueKind.LongKind):
      val result = label[Result]("result")

    val sustained = Alert.Count.unsafeFrom(
      id = s"$Id-sustained",
      description = "failures for two minutes",
      signal = Signal.count(Jobs)(Jobs.result === Result.Failed),
      window = 1.minute,
      critical = 0,
      pendingFor = Some(2.minutes)
    )

    private val failed = List(Jobs.result := Result.Failed)

    val scenario = Scenario(Id, "a spike shorter than pendingFor never fires", List(sustained), Set(Feature.Count, Feature.PendingFor))(
      emit(_.add(Jobs)(0L, failed*)),
      Advance(20.seconds),
      emit(_.add(Jobs)(3L, failed*)), // holds for ~1 minute only
      hold(150.seconds)()
    )

  val all: List[Scenario] = List(PendingFor.scenario, Spike.scenario)
