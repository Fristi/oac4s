package oac4s.squants

import _root_.squants.{Quantity, UnitOfMeasure}
import oac4s.ValueKind

/** [[ValueKind]]s for squants quantities, for any unit of measure. A counter accepts a quantity in any unit of its
  * dimension (e.g. `Kibibytes(2)` for a bytes counter) and records it converted to the kind's unit.
  * {{{
  * object ResponseBytes extends CounterDef[Information]("http.response.size", SquantsKinds.long(Bytes, "By"))
  * alg.add(ctr, Kibibytes(2))   // recorded as 2048, unit "By"
  * }}}
  */
object SquantsKinds:
  /** Records quantities as a `Double` in `in`, exported with the OpenTelemetry (UCUM) unit `otelUnit`. */
  def double[Q <: Quantity[Q]](in: UnitOfMeasure[Q], otelUnit: String): ValueKind[Q] =
    ValueKind.DoubleKind.contramap[Q](_.to(in)).withUnit(otelUnit)

  /** Records quantities as a `Long` in `in` (rounded to the nearest whole unit, halves away from zero), exported
    * with `otelUnit`.
    */
  def long[Q <: Quantity[Q]](in: UnitOfMeasure[Q], otelUnit: String): ValueKind[Q] =
    ValueKind.LongKind.contramap[Q](q => roundHalfAway(q.to(in))).withUnit(otelUnit)

  // Symmetric, unlike `math.round`: adding `x` and then `-x` to an up-down counter nets to zero.
  private def roundHalfAway(x: Double): Long = if x < 0 then -math.round(-x) else math.round(x)
