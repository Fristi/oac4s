package oac4s

trait Primitives[F[_]]:
  def long: F[Long]
  def double: F[Double]
