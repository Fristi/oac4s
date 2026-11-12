package oac4s.alerts.testkit

import cats.MonadThrow
import cats.syntax.all.*
import oac4s.{CounterAlgebra, CounterDef, LabelValue, Primitives}

/** A test counter tagged with the metric definition `M` it was created from (nominal, so foreign labels are
  * rejected at compile time).
  */
final class TestCounter[M, A] private[testkit] (val definition: CounterDef[A], private[testkit] val toDouble: A => Double)

/** In-memory [[CounterAlgebra]] that only records increments into a [[MetricRecorder]]. It has no notion of
  * time or alerts; pair it with a [[TestAlertRuntime]] to evaluate alerts over the recorded samples.
  */
final class TestCounterAlgebra[F[_]: MonadThrow](recorder: MetricRecorder[F]) extends CounterAlgebra[F]:
  type Counter[M, A]   = TestCounter[M, A]
  type CounterValue[A] = A => Double

  protected val CounterValues: Primitives[[A] =>> A => Double] = new:
    def long: Long => Double     = _.toDouble
    def double: Double => Double = identity
    def contramap[A, B](fa: A => Double)(f: B => A): B => Double = f.andThen(fa)

  def counter[A](definition: CounterDef[A]): F[Counter[definition.type, A]] =
    TestCounter[definition.type, A](definition, definition.kind.select(CounterValues)).pure[F]

  protected def record[M, A](counter: Counter[M, A], value: A, labels: LabelValue[M]*): F[Unit] =
    val delta = counter.toDouble(value)
    if delta < 0 || delta.isNaN then
      MonadThrow[F].raiseError(
        IllegalArgumentException(s"${counter.definition.name}: counters are monotonic, got $value")
      )
    else recorder.record(counter.definition.name, labels.map(_.toPair).toMap, delta)
