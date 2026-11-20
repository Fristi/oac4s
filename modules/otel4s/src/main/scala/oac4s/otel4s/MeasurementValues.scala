package oac4s.otel4s

import oac4s.Primitives
import org.typelevel.otel4s.metrics.MeasurementValue

/** [[Primitives]] for otel4s instruments, shared by all otel4s algebras. */
private[otel4s] object MeasurementValues extends Primitives[MeasurementValue]:
  def long: MeasurementValue[Long]                                             = MeasurementValue[Long]
  def double: MeasurementValue[Double]                                         = MeasurementValue[Double]
  def contramap[A, B](fa: MeasurementValue[A])(f: B => A): MeasurementValue[B] = fa.contramap(f)
