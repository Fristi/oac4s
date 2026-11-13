package oac4s

import scala.annotation.implicitNotFound

/** Evidence that a counter of `A` accepts values of `B`, and how to turn them into an `A`. Lets typed kinds take
  * values in any compatible unit, e.g. kilobytes into a bytes counter. Modules for unit libraries provide instances
  * (`import oac4s.coulomb.given`); squants needs none since a quantity's type is its dimension, not its unit.
  */
@implicitNotFound(
  "A counter of ${A} does not accept ${B}. For coulomb quantities in another unit, add `import oac4s.coulomb.given`."
)
trait Accepts[A, B]:
  def apply(value: B): A

object Accepts:
  /** Values of the counter's own type, or a subtype of it. */
  given same[A, B <: A]: Accepts[A, B] = b => b

  /** Integer literals into `Long` / `Double` counters, as the compiler would widen them. */
  given intToLong: Accepts[Long, Int]     = _.toLong
  given intToDouble: Accepts[Double, Int] = _.toDouble
