package oac4s.alerts.testkit

import cats.MonadThrow
import oac4s.{LabelValue, Primitives, UpDownCounterAlgebra, UpDownCounterDef}

/** A test up-down counter tagged with the metric definition `M` it was created from. */
final class TestUpDownCounter[M, A] private[testkit] (val definition: UpDownCounterDef[A])

/** In-memory [[UpDownCounterAlgebra]]: every amount, positive or negative, is recorded into a [[MetricRecorder]] as
  * a delta under the definition's name. The series' value is the sum of its deltas.
  */
final class TestUpDownCounterAlgebra[F[_]: MonadThrow](recorder: MetricRecorder[F]) extends UpDownCounterAlgebra[F]:
  type UpDownCounter[M, A]   = TestUpDownCounter[M, A]
  type UpDownCounterValue[A] = Unit

  // Unused: values are converted with `ValueKind.toDouble`.
  protected val UpDownCounterValues: Primitives[[A] =>> Unit] = TestValues.none

  protected def createUpDownCounter[A](definition: UpDownCounterDef[A]): F[UpDownCounter[definition.type, A]] =
    MonadThrow[F].pure(TestUpDownCounter[definition.type, A](definition))

  protected def addValue[M, A](counter: UpDownCounter[M, A], value: A, labels: LabelValue[M]*): F[Unit] =
    val d     = counter.definition
    val delta = d.kind.toDouble(value)
    if !java.lang.Double.isFinite(delta) then MonadThrow[F].raiseError(IllegalArgumentException(s"${d.name}: cannot add $value"))
    else recorder.record(d.name, labels.map(_.toPair).toMap, delta)
