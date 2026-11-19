package oac4s.alerts.conformance.scenarios

import oac4s.{CounterDef, ValueKind}
import oac4s.alerts.*
import oac4s.alerts.conformance.{Feature, Instance, Scenario}
import oac4s.alerts.conformance.Step.*
import oac4s.filter.*
import scala.concurrent.duration.*

object CountScenarios:
  /** Fires strictly above the threshold, ignores events outside the filter, resolves once events leave the window. */
  object Threshold:
    final val Id = "count_threshold"

    object Events extends CounterDef[Long](Scenario.metricPrefix(Id) + "events", ValueKind.LongKind):
      val result = label[Result]("result")
      val failure = label[Kind]("kind")

    val fatal = Alert.Count.unsafeFrom(
      id = s"$Id-fatal",
      description = "fatal failures",
      signal = Signal.count(Events)(Events.result === Result.Failed && Events.failure === Kind.Fatal),
      window = 1.minute,
      critical = 5
    )

    private val fatalL     = List(Events.result := Result.Failed, Events.failure := Kind.Fatal)
    private val transientL = List(Events.result := Result.Failed, Events.failure := Kind.Transient)

    val scenario = Scenario(Id, "count fires above the threshold and resolves when events leave the window", List(fatal), Set(Feature.Count))(
      emit(e => e.add(Events)(0L, fatalL*) *> e.add(Events)(0L, transientL*)),
      Advance(20.seconds),
      hold(20.seconds)(),
      emit(_.add(Events)(3L, fatalL*)), // t=40: 3 is not above 5
      hold(20.seconds)(),
      emit(_.add(Events)(4L, fatalL*)), // t=60: 7 in the window
      expectWithin(10.seconds)(Instance.critical(fatal)),
      emit(_.add(Events)(9L, transientL*)), // outside the filter
      hold(20.seconds)(Instance.critical(fatal)),
      expectWithin(60.seconds)() // the t=40 batch leaves at t=100, leaving 4
    )

  /** `Below` on a count: no events in the window counts as zero. */
  object Below:
    final val Id = "count_below"

    object Beats extends CounterDef[Long](Scenario.metricPrefix(Id) + "beats", ValueKind.LongKind)

    val stopped = Alert.Count.unsafeFrom(
      id = s"$Id-stopped",
      description = "heartbeats stopped",
      signal = Signal.count(Beats)(Filter.All()),
      window = 1.minute,
      critical = 1,
      comparator = Comparator.Below
    )

    val scenario = Scenario(Id, "count below a threshold fires on an empty window", List(stopped), Set(Feature.Count, Feature.ComparatorBelow))(
      emit(_.add(Beats)(0L)),
      Advance(10.seconds),
      expect(Instance.critical(stopped)),
      emit(_.add(Beats)(3L)),
      expectWithin(10.seconds)(),
      hold(30.seconds)(),
      expectWithin(60.seconds)(Instance.critical(stopped)) // the beats leave the window at t=70
    )

  /** A count over series that never existed is zero, not missing. */
  object Absent:
    final val Id = "count_absent"

    object Never extends CounterDef[Long](Scenario.metricPrefix(Id) + "never", ValueKind.LongKind)

    val below = Alert.Count.unsafeFrom(s"$Id-below", "never emitted, below", Signal.count(Never)(Filter.All()), 1.minute, critical = 1, comparator = Comparator.Below)
    val above = Alert.Count.unsafeFrom(s"$Id-above", "never emitted, above", Signal.count(Never)(Filter.All()), 1.minute, critical = 0)

    val scenario = Scenario(Id, "a count over series that never existed is zero", List(below, above), Set(Feature.Count, Feature.ComparatorBelow, Feature.AbsentSeries))(
      Advance(10.seconds),
      expect(Instance.critical(below)),
      hold(30.seconds)(Instance.critical(below))
    )

  val all: List[Scenario] = List(Threshold.scenario, Below.scenario, Absent.scenario)
