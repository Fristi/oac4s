package oac4s.squants

import _root_.squants.{Quantity, UnitOfMeasure}
import _root_.squants.information.{Bytes, Information}
import _root_.squants.time.{Milliseconds, Seconds, Time}
import oac4s.ValueKind

/** [[ValueKind]]s for squants quantities. A counter accepts a quantity in any unit of its dimension (e.g.
  * `Kibibytes(2)` for a bytes counter) and records it converted to the kind's unit.
  * {{{
  * object ResponseBytes extends CounterDef[Information]("http.response.size", SquantsKinds.bytes)
  * alg.add(ctr, Kibibytes(2))   // recorded as 2048, unit "By"
  * }}}
  */
object SquantsKinds:
  /** Records quantities as a `Double` in `in`, exported with the OpenTelemetry (UCUM) unit `otelUnit`. */
  def double[Q <: Quantity[Q]](in: UnitOfMeasure[Q], otelUnit: String): ValueKind[Q] =
    ValueKind.DoubleKind.contramap[Q](_.to(in)).withUnit(otelUnit)

  /** Records quantities as a `Long` in `in` (rounded to the nearest whole unit), exported with `otelUnit`. */
  def long[Q <: Quantity[Q]](in: UnitOfMeasure[Q], otelUnit: String): ValueKind[Q] =
    ValueKind.LongKind.contramap[Q](q => math.round(q.to(in))).withUnit(otelUnit)

  /** Whole bytes (`"By"`). */
  val bytes: ValueKind[Information] = long(Bytes, "By")

  /** Seconds (`"s"`). */
  val seconds: ValueKind[Time] = double(Seconds, "s")

  /** Milliseconds (`"ms"`). */
  val milliseconds: ValueKind[Time] = double(Milliseconds, "ms")
