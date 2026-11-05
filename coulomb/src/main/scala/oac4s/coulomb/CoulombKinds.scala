package oac4s.coulomb

import _root_.coulomb.{`*`, Quantity}
import _root_.coulomb.units.info.Byte
import _root_.coulomb.units.si.Second
import _root_.coulomb.units.si.prefixes.Milli
import oac4s.ValueKind

/** [[ValueKind]]s for coulomb quantities. The unit is part of the type, so a counter only accepts quantities in
  * exactly its unit. Recording a `Quantity[Long, Kilo * Byte]` into a bytes counter does not compile; convert it
  * explicitly with `.toUnit[Byte]` (coulomb only converts fractional values implicitly, so for `Long` go through
  * `Double`: `2.0.withUnit[Kilo * Byte].toUnit[Byte].toValue[Long]`, with `spire.std.any.given` in scope).
  * {{{
  * object ResponseBytes extends CounterDef[Quantity[Long, Byte]]("http.response.size", CoulombKinds.bytes)
  * alg.add(ctr, 2048L.withUnit[Byte])   // recorded as 2048, unit "By"
  * }}}
  */
object CoulombKinds:
  /** Records `Quantity[Long, U]` by its value, exported with the OpenTelemetry (UCUM) unit `otelUnit`. */
  def long[U](otelUnit: String): ValueKind[Quantity[Long, U]] =
    ValueKind.LongKind.contramap[Quantity[Long, U]](_.value).withUnit(otelUnit)

  /** Records `Quantity[Double, U]` by its value, exported with the OpenTelemetry (UCUM) unit `otelUnit`. */
  def double[U](otelUnit: String): ValueKind[Quantity[Double, U]] =
    ValueKind.DoubleKind.contramap[Quantity[Double, U]](_.value).withUnit(otelUnit)

  /** Whole bytes (`"By"`). */
  val bytes: ValueKind[Quantity[Long, Byte]] = long[Byte]("By")

  /** Seconds (`"s"`). */
  val seconds: ValueKind[Quantity[Double, Second]] = double[Second]("s")

  /** Milliseconds (`"ms"`). */
  val milliseconds: ValueKind[Quantity[Double, Milli * Second]] = double[Milli * Second]("ms")
