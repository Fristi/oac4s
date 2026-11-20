package oac4s.otel4s

import cats.Functor
import oac4s.{LabelValue, Primitives, UpDownCounterAlgebra, UpDownCounterDef}
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.metrics.{MeasurementValue, Meter}
import org.typelevel.otel4s.metrics.UpDownCounter as OUpDownCounter

/** An otel4s up-down counter tagged with the metric definition `M` it was created from. */
final class Otel4sUpDownCounter[F[_], M, A] private[otel4s] (val underlying: OUpDownCounter[F, A])

/** [[UpDownCounterAlgebra]] on otel4s. */
final class Otel4sUpDownCounterAlgebra[F[_]: Functor](meter: Meter[F]) extends UpDownCounterAlgebra[F]:
  type UpDownCounter[M, A]   = Otel4sUpDownCounter[F, M, A]
  type UpDownCounterValue[A] = MeasurementValue[A]

  protected val UpDownCounterValues: Primitives[MeasurementValue] = MeasurementValues

  protected def createUpDownCounter[A](definition: UpDownCounterDef[A]): F[UpDownCounter[definition.type, A]] =
    given MeasurementValue[A] = definition.kind.select(UpDownCounterValues)
    val b0 = meter.upDownCounter[A](definition.name)
    val b1 = definition.description.fold(b0)(b0.withDescription)
    Functor[F].map(definition.effectiveUnit.fold(b1)(b1.withUnit).create)(
      Otel4sUpDownCounter[F, definition.type, A](_)
    )

  protected def addValue[M, A](counter: UpDownCounter[M, A], value: A, labels: LabelValue[M]*): F[Unit] =
    counter.underlying.add(value, labels.map(l => Attribute(l.key, l.value))*)
