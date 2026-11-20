package oac4s.coulomb

import _root_.coulomb.Quantity
import _root_.coulomb.conversion.{Coefficient, ValueConversion}
import _root_.coulomb.syntax.withUnit
import oac4s.{Accepts, ValueKind}

/** [[ValueKind]]s for coulomb quantities, for any unit `U`. The counter's unit is part of its type; with
  * `import oac4s.coulomb.given` it also accepts quantities in any convertible unit and value type, converted on
  * `add`. Incompatible units (bytes into a seconds counter) still fail to compile.
  * {{{
  * import oac4s.coulomb.given
  * object ResponseBytes extends CounterDef[Quantity[Long, Byte]]("http.response.size", CoulombKinds.long[Byte]("By"))
  * alg.add(ctr, 2048L.withUnit[Byte])        // recorded as 2048, unit "By"
  * alg.add(ctr, 2L.withUnit[Kilo * Byte])    // recorded as 2000
  * }}}
  */
object CoulombKinds:
  /** Records `Quantity[Long, U]` by its value, exported with the OpenTelemetry (UCUM) unit `otelUnit`. */
  def long[U](otelUnit: String): ValueKind[Quantity[Long, U]] =
    ValueKind.LongKind.contramap[Quantity[Long, U]](_.value).withUnit(otelUnit)

  /** Records `Quantity[Double, U]` by its value, exported with the OpenTelemetry (UCUM) unit `otelUnit`. */
  def double[U](otelUnit: String): ValueKind[Quantity[Double, U]] =
    ValueKind.DoubleKind.contramap[Quantity[Double, U]](_.value).withUnit(otelUnit)

/** A `Double` counter in `UT` accepts any quantity convertible to it. */
given acceptsDouble[VF, UF, UT](using
    v: ValueConversion[VF, Double],
    c: Coefficient[Double, UF, UT]
): Accepts[Quantity[Double, UT], Quantity[VF, UF]] =
  q => (v(q.value) * c.value).withUnit[UT]

/** A `Long` counter in `UT` accepts any quantity convertible to it, rounded to the nearest whole `UT` (halves away from zero). `Long`
  * quantities scaled by a whole factor (bytes to bytes, kilobytes to bytes) are converted exactly.
  */
given acceptsLong[VF, UF, UT](using
    v: ValueConversion[VF, Double],
    c: Coefficient[Double, UF, UT]
): Accepts[Quantity[Long, UT], Quantity[VF, UF]] =
  q =>
    val n = q.value match
      case l: Long if c.value.isWhole => l * c.value.toLong
      case other                      => roundHalfAway(v(other) * c.value)
    n.withUnit[UT]

// Symmetric, unlike `math.round`: adding `x` and then `-x` to an up-down counter nets to zero.
private def roundHalfAway(x: Double): Long = if x < 0 then -math.round(-x) else math.round(x)
