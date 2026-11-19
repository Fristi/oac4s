package oac4s.alerts.conformance.scenarios

import oac4s.{CounterDef, ValueKind}
import oac4s.alerts.*
import oac4s.alerts.conformance.{Feature, Instance, Scenario, Tolerance}
import oac4s.alerts.conformance.Step.*
import oac4s.filter.*
import scala.concurrent.duration.*

object FilterScenarios:
  /** `=!=` matches series without the label; `in` matches any listed value. */
  object Operators:
    final val Id = "filter_operators"

    object Jobs extends CounterDef[Long](Scenario.metricPrefix(Id) + "jobs", ValueKind.LongKind):
      val result = label[Result]("result")
      val failure = label[Kind]("kind")

    val notFatal  = Alert.Count.unsafeFrom(s"$Id-not-fatal", "not fatal", Signal.count(Jobs)(Jobs.failure =!= Kind.Fatal), 1.minute, critical = 2)
    val anyKind   = Alert.Count.unsafeFrom(s"$Id-any-kind", "any kind", Signal.count(Jobs)(Jobs.failure.in(Kind.Fatal, Kind.Transient)), 1.minute, critical = 2)
    val transient = Alert.Count.unsafeFrom(s"$Id-transient", "transient", Signal.count(Jobs)(Jobs.failure === Kind.Transient), 1.minute, critical = 0)

    private val ok    = List(Jobs.result := Result.Ok) // no `kind` label at all
    private val fatal = List(Jobs.result := Result.Failed, Jobs.failure := Kind.Fatal)

    val scenario = Scenario(Id, "NotEq matches an absent label, In matches any listed value", List(notFatal, anyKind, transient), Set(Feature.Count, Feature.FilterNotEq, Feature.FilterIn))(
      emit(e => e.add(Jobs)(0L, ok*) *> e.add(Jobs)(0L, fatal*)),
      Advance(20.seconds),
      emit(e => e.add(Jobs)(3L, ok*) *> e.add(Jobs)(3L, fatal*)),
      expectWithin(10.seconds)(Instance.critical(notFatal), Instance.critical(anyKind)),
      expectValue(Signal.count(Jobs)(Jobs.failure =!= Kind.Fatal), 1.minute, Some(3), Tolerance.Relative(0.15)),
      expectValue(Signal.count(Jobs)(Jobs.failure.in(Kind.Fatal, Kind.Transient)), 1.minute, Some(3), Tolerance.Relative(0.15)),
      hold(20.seconds)(Instance.critical(notFatal), Instance.critical(anyKind))
    )

  val all: List[Scenario] = List(Operators.scenario)
