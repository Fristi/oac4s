package oac4s

/** Backend evidence for the primitive value types, plus how to adapt it to a derived type (see
  * [[ValueKind.contramap]]).
  */
trait Primitives[F[_]]:
  def long: F[Long]
  def double: F[Double]
  def contramap[A, B](fa: F[A])(f: B => A): F[B]
