package oac4s

/** Records observations into histograms. The histogram counterpart of [[CounterAlgebra]]; backends implement both
  * as separate instances.
  */
trait HistogramAlgebra[F[_]]:
  /** Backend instrument for the metric `M` (the singleton type of its [[HistogramDef]]). Backends must make this a
    * nominal type (not an alias ignoring `M`) so labels of other metrics are rejected.
    */
  type Histogram[M, A]
  type HistogramValue[A]

  protected def HistogramValues: Primitives[HistogramValue]

  /** Creates the runtime instrument for a pure [[HistogramDef]], with its explicit bucket boundaries, or `Left` if
    * the definition is invalid (see [[MetricDef.validate]]). Validation is pure, so it happens before running `F`.
    */
  final def histogram[A](definition: HistogramDef[A]): Either[String, F[Histogram[definition.type, A]]] =
    definition.validate.map(_ => createHistogram(definition))

  /** Like [[histogram]], but throws `IllegalArgumentException` on an invalid definition. */
  final def unsafeHistogram[A](definition: HistogramDef[A]): F[Histogram[definition.type, A]] =
    histogram(definition).fold(e => throw IllegalArgumentException(e), identity)

  /** Backend hook behind [[histogram]]: creates the instrument for an already validated definition. */
  protected def createHistogram[A](definition: HistogramDef[A]): F[Histogram[definition.type, A]]

  /** Records one observation; only labels declared on the histogram's own definition are accepted. `value` is
    * converted to `A` first via [[Accepts]], e.g. milliseconds into a seconds histogram.
    */
  final def record[M, A, B](histogram: Histogram[M, A], value: B, labels: LabelValue[M]*)(using
      accepts: Accepts[A, B]
  ): F[Unit] =
    recordValue(histogram, accepts(value), labels*)

  /** Backend hook behind [[record]]: records a value already in the histogram's own type. */
  protected def recordValue[M, A](histogram: Histogram[M, A], value: A, labels: LabelValue[M]*): F[Unit]

object HistogramAlgebra:
  /** A [[HistogramAlgebra]] whose histogram type is known to be `H`. */
  type Aux[F[_], H[_, _]] = HistogramAlgebra[F] { type Histogram[M, A] = H[M, A] }
