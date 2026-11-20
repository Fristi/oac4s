package oac4s.otel4s

import cats.Functor
import oac4s.{CounterAlgebra, CounterDef, LabelValue, Primitives}
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.metrics.{MeasurementValue, Meter}
import org.typelevel.otel4s.metrics.Counter as OCounter

/** An otel4s counter tagged with the metric definition `M` it was created from. */
final class Otel4sCounter[F[_], M, A] private[otel4s] (val underlying: OCounter[F, A])

final class Otel4sCounterAlgebra[F[_]: Functor](meter: Meter[F]) extends CounterAlgebra[F]:
  type Counter[M, A]   = Otel4sCounter[F, M, A]
  type CounterValue[A] = MeasurementValue[A]

  protected val CounterValues: Primitives[MeasurementValue] = new:
    def long: MeasurementValue[Long]     = MeasurementValue[Long]
    def double: MeasurementValue[Double] = MeasurementValue[Double]
    def contramap[A, B](fa: MeasurementValue[A])(f: B => A): MeasurementValue[B] = fa.contramap(f)

  protected def createCounter[A](definition: CounterDef[A]): F[Counter[definition.type, A]] =
    given MeasurementValue[A] = definition.kind.select(CounterValues)
    val b0 = meter.counter[A](definition.name)
    val b1 = definition.description.fold(b0)(b0.withDescription)
    Functor[F].map(definition.effectiveUnit.fold(b1)(b1.withUnit).create)(Otel4sCounter[F, definition.type, A](_))

  protected def addValue[M, A](counter: Counter[M, A], value: A, labels: LabelValue[M]*): F[Unit] =
    counter.underlying.add(value, labels.map(l => Attribute(l.key, l.value))*)
