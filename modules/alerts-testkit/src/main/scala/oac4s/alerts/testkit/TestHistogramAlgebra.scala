package oac4s.alerts.testkit

import cats.MonadThrow
import cats.syntax.all.*
import oac4s.{HistogramAlgebra, HistogramDef, LabelValue, Primitives}

/** A test histogram tagged with the metric definition `M` it was created from. */
final class TestHistogram[M, A] private[testkit] (val definition: HistogramDef[A])

/** In-memory [[HistogramAlgebra]]. Each observation is recorded into a [[MetricRecorder]] as the series Prometheus
  * keeps for a classic histogram, named after the definition: `<name>_bucket` (`+1` on every bucket whose `le` bound
  * is at least the value, including `+Inf`), `<name>_sum` (`+value`) and `<name>_count` (`+1`).
  */
final class TestHistogramAlgebra[F[_]: MonadThrow](recorder: MetricRecorder[F]) extends HistogramAlgebra[F]:
  type Histogram[M, A]   = TestHistogram[M, A]
  type HistogramValue[A] = Unit

  // Unused: values are converted with `ValueKind.toDouble`.
  protected val HistogramValues: Primitives[[A] =>> Unit] = TestValues.none

  protected def createHistogram[A](definition: HistogramDef[A]): F[Histogram[definition.type, A]] =
    TestHistogram[definition.type, A](definition).pure[F]

  protected def recordValue[M, A](histogram: Histogram[M, A], value: A, labels: LabelValue[M]*): F[Unit] =
    val d = histogram.definition
    val v = d.kind.toDouble(value)
    if v.isNaN then MonadThrow[F].raiseError(IllegalArgumentException(s"${d.name}: cannot record NaN"))
    else
      val ls      = labels.map(_.toPair).toMap
      val buckets = d.bounds.filter(v <= _).map(TestHistogramAlgebra.le) :+ TestHistogramAlgebra.Inf
      buckets.traverse_(le => recorder.record(s"${d.name}_bucket", ls + ("le" -> le), 1)) *>
        recorder.record(s"${d.name}_sum", ls, v) *>
        recorder.record(s"${d.name}_count", ls, 1)

object TestHistogramAlgebra:
  val Inf = "+Inf"

  /** `le` label value of a bucket bound, formatted as Prometheus does: `0.3`, `1`, `250`. */
  def le(bound: Double): String = BigDecimal(bound).bigDecimal.stripTrailingZeros.toPlainString
