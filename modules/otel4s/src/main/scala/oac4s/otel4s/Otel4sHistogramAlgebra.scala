package oac4s.otel4s

import cats.Functor
import oac4s.{HistogramAlgebra, HistogramDef, LabelValue, Primitives}
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.metrics.{BucketBoundaries, MeasurementValue, Meter}
import org.typelevel.otel4s.metrics.Histogram as OHistogram

/** An otel4s histogram tagged with the metric definition `M` it was created from. */
final class Otel4sHistogram[F[_], M, A] private[otel4s] (val underlying: OHistogram[F, A])

/** [[HistogramAlgebra]] on otel4s. Instruments use the definition's explicit bucket boundaries. */
final class Otel4sHistogramAlgebra[F[_]: Functor](meter: Meter[F]) extends HistogramAlgebra[F]:
  type Histogram[M, A]   = Otel4sHistogram[F, M, A]
  type HistogramValue[A] = MeasurementValue[A]

  protected val HistogramValues: Primitives[MeasurementValue] = new:
    def long: MeasurementValue[Long]     = MeasurementValue[Long]
    def double: MeasurementValue[Double] = MeasurementValue[Double]
    def contramap[A, B](fa: MeasurementValue[A])(f: B => A): MeasurementValue[B] = fa.contramap(f)

  protected def createHistogram[A](definition: HistogramDef[A]): F[Histogram[definition.type, A]] =
    given MeasurementValue[A] = definition.kind.select(HistogramValues)
    val b0 = meter.histogram[A](definition.name).withExplicitBucketBoundaries(BucketBoundaries(definition.bounds))
    val b1 = definition.description.fold(b0)(b0.withDescription)
    Functor[F].map(definition.effectiveUnit.fold(b1)(b1.withUnit).create)(Otel4sHistogram[F, definition.type, A](_))

  protected def recordValue[M, A](histogram: Histogram[M, A], value: A, labels: LabelValue[M]*): F[Unit] =
    histogram.underlying.record(value, labels.map(l => Attribute(l.key, l.value))*)
