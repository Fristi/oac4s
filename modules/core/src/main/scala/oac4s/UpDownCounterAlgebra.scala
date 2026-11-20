package oac4s

/** Adds positive or negative amounts to up-down counters. The non-monotonic counterpart of [[CounterAlgebra]]. */
trait UpDownCounterAlgebra[F[_]]:
  /** Backend instrument for the metric `M` (the singleton type of its [[UpDownCounterDef]]). Backends must make this
    * a nominal type (not an alias ignoring `M`) so labels of other metrics are rejected.
    */
  type UpDownCounter[M, A]
  type UpDownCounterValue[A]

  protected def UpDownCounterValues: Primitives[UpDownCounterValue]

  /** Creates the runtime instrument for a pure [[UpDownCounterDef]], or `Left` if the definition is invalid (see
    * [[MetricDef.validate]]). Validation is pure, so it happens before (and without) running `F`.
    */
  final def upDownCounter[A](definition: UpDownCounterDef[A]): Either[String, F[UpDownCounter[definition.type, A]]] =
    definition.validate.map(_ => createUpDownCounter(definition))

  /** Like [[upDownCounter]], but throws `IllegalArgumentException` on an invalid definition. */
  final def unsafeUpDownCounter[A](definition: UpDownCounterDef[A]): F[UpDownCounter[definition.type, A]] =
    upDownCounter(definition).fold(e => throw IllegalArgumentException(e), identity)

  /** Backend hook behind [[upDownCounter]]: creates the instrument for an already validated definition. */
  protected def createUpDownCounter[A](definition: UpDownCounterDef[A]): F[UpDownCounter[definition.type, A]]

  /** Adds `value`, which may be negative; only labels declared on the counter's own definition are accepted.
    * `value` is converted to `A` first via [[Accepts]].
    */
  final def add[M, A, B](counter: UpDownCounter[M, A], value: B, labels: LabelValue[M]*)(using
      accepts: Accepts[A, B]
  ): F[Unit] =
    addValue(counter, accepts(value), labels*)

  final def inc[M, A](counter: UpDownCounter[M, A], labels: LabelValue[M]*)(using N: Numeric[A]): F[Unit] =
    addValue(counter, N.one, labels*)

  final def dec[M, A](counter: UpDownCounter[M, A], labels: LabelValue[M]*)(using N: Numeric[A]): F[Unit] =
    addValue(counter, N.negate(N.one), labels*)

  /** Backend hook behind [[add]], [[inc]] and [[dec]]: adds a value already in the counter's own type. */
  protected def addValue[M, A](counter: UpDownCounter[M, A], value: A, labels: LabelValue[M]*): F[Unit]

object UpDownCounterAlgebra:
  /** An [[UpDownCounterAlgebra]] whose counter type is known to be `U`. */
  type Aux[F[_], U[_, _]] = UpDownCounterAlgebra[F] { type UpDownCounter[M, A] = U[M, A] }
