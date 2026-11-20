package oac4s.otel4s

import cats.Functor
import oac4s.{GaugeAlgebra, GaugeDef, LabelValue, Primitives}
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.metrics.{MeasurementValue, Meter}
import org.typelevel.otel4s.metrics.Gauge as OGauge

/** An otel4s gauge tagged with the metric definition `M` it was created from. */
final class Otel4sGauge[F[_], M, A] private[otel4s] (val underlying: OGauge[F, A])

/** [[GaugeAlgebra]] on otel4s' synchronous gauge. */
final class Otel4sGaugeAlgebra[F[_]: Functor](meter: Meter[F]) extends GaugeAlgebra[F]:
  type Gauge[M, A]   = Otel4sGauge[F, M, A]
  type GaugeValue[A] = MeasurementValue[A]

  protected val GaugeValues: Primitives[MeasurementValue] = MeasurementValues

  protected def createGauge[A](definition: GaugeDef[A]): F[Gauge[definition.type, A]] =
    given MeasurementValue[A] = definition.kind.select(GaugeValues)
    val b0 = meter.gauge[A](definition.name)
    val b1 = definition.description.fold(b0)(b0.withDescription)
    Functor[F].map(definition.effectiveUnit.fold(b1)(b1.withUnit).create)(Otel4sGauge[F, definition.type, A](_))

  protected def recordValue[M, A](gauge: Gauge[M, A], value: A, labels: LabelValue[M]*): F[Unit] =
    gauge.underlying.record(value, labels.map(l => Attribute(l.key, l.value))*)
