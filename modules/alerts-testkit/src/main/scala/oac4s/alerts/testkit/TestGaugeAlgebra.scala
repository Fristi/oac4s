package oac4s.alerts.testkit

import cats.MonadThrow
import oac4s.{GaugeAlgebra, GaugeDef, LabelValue, Primitives}

/** A test gauge tagged with the metric definition `M` it was created from. */
final class TestGauge[M, A] private[testkit] (val definition: GaugeDef[A])

/** In-memory [[GaugeAlgebra]]: every value is recorded into a [[MetricRecorder]] with [[MetricRecorder.set]] under
  * the definition's name. The series keeps its last value until the next record.
  */
final class TestGaugeAlgebra[F[_]: MonadThrow](recorder: MetricRecorder[F]) extends GaugeAlgebra[F]:
  type Gauge[M, A]   = TestGauge[M, A]
  type GaugeValue[A] = Unit

  // Unused: values are converted with `ValueKind.toDouble`.
  protected val GaugeValues: Primitives[[A] =>> Unit] = TestValues.none

  protected def createGauge[A](definition: GaugeDef[A]): F[Gauge[definition.type, A]] =
    MonadThrow[F].pure(TestGauge[definition.type, A](definition))

  protected def recordValue[M, A](gauge: Gauge[M, A], value: A, labels: LabelValue[M]*): F[Unit] =
    val d = gauge.definition
    val v = d.kind.toDouble(value)
    if !java.lang.Double.isFinite(v) then MonadThrow[F].raiseError(IllegalArgumentException(s"${d.name}: cannot record $value"))
    else recorder.set(d.name, labels.map(_.toPair).toMap, v)
