package oac4s.alerts.conformance.scenarios

import cats.syntax.all.*
import oac4s.{CounterDef, ValueKind}
import oac4s.alerts.*
import oac4s.alerts.conformance.{Feature, Instance, Scenario}
import oac4s.alerts.conformance.Step.*
import oac4s.filter.*
import scala.concurrent.duration.*

/** Each [[OnMissingData]] option on the same timeline: one group goes quiet while the other still reports, then
  * both are quiet. A grouped and an ungrouped failure-rate alert run side by side.
  *
  * {{{
  * t=10   no data anywhere                          S0
  * t=20   Invoice 75% failed, Refund 0%             S1: both alerts fire for Invoice
  * t=70   Invoice quiet, Refund still reports 0%    S2: the Invoice group is missing
  * t=100  both quiet                                S3: everything is missing
  * }}}
  */
object MissingDataScenarios:
  final class Calls(id: String) extends CounterDef[Long](Scenario.metricPrefix(id) + "calls", ValueKind.LongKind):
    val handler = label[Handler]("handler")
    val result  = label[Result]("result")

  private val Inv = "handler" -> "Invoice"
  private val Ref = "handler" -> "Refund"

  def scenario(option: OnMissingData): Scenario =
    val id    = s"missing_${option.toString.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase}"
    val calls = Calls(id)

    def rate(name: String, groupBy: List[oac4s.Label[?, ?]]) = Alert.Ratio.unsafeFrom(
      id = s"$id-$name",
      description = s"failure rate ($name)",
      signal = Signal.ratio(calls)(base = Filter.All(), subset = calls.result === Result.Failed),
      window = 1.minute,
      critical = Percent(50),
      groupBy = groupBy,
      onMissingData = option
    )
    val grouped = rate("grouped", List(calls.handler))
    val single  = rate("single", Nil)

    def l(h: Handler, r: Result) = List(calls.handler := h, calls.result := r)

    val firing = Set(Instance.critical(grouped, Inv), Instance.critical(single))
    val allMissing = Set(Instance.noData(grouped, Inv), Instance.noData(grouped, Ref), Instance.noData(single))
    val (s0, s2, s3) = option match
      case OnMissingData.Resolve                                 => (Set.empty, Set.empty, Set.empty)
      case OnMissingData.Default                                 => (Set.empty, Set(Instance.critical(grouped, Inv)), Set(Instance.critical(grouped, Inv)))
      case OnMissingData.ShowNoData | OnMissingData.NotifyNoData => (allMissing, Set(Instance.noData(grouped, Inv)), allMissing)

    Scenario(id, s"$option: a group going quiet, then everything", List(grouped, single), Set(Feature.Ratio, Feature.GroupBy, Feature.OnMissing(option)))(
      emit(e => Handler.values.toList.flatMap(h => Result.values.toList.map(l(h, _))).traverse_(ls => e.add(calls)(0L, ls*))),
      Advance(10.seconds),
      Expect(s0, Duration.Zero),
      emit(e => e.add(calls)(10L, l(Handler.Invoice, Result.Ok)*) *> e.add(calls)(30L, l(Handler.Invoice, Result.Failed)*) *>
        e.add(calls)(10L, l(Handler.Refund, Result.Ok)*)),
      Expect(firing, 10.seconds),
      Hold(firing, 20.seconds),
      // t=40: Refund keeps reporting until t=100. Enough to put `single` clearly below 50% (30 / 80), so
      // Prometheus' extrapolation can't flap it around the threshold.
      emit(_.add(calls)(30L, l(Handler.Refund, Result.Ok)*)),
      Expect(s2, 40.seconds),
      Hold(s2, 20.seconds),
      Expect(s3, 30.seconds),
      Hold(s3, 30.seconds)
    )

  val all: List[Scenario] = OnMissingData.values.toList.map(scenario)
