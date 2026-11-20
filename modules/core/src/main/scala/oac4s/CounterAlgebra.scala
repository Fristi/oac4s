package oac4s

trait CounterAlgebra[F[_]]:
  /** Backend instrument for the metric `M` (the singleton type of its [[CounterDef]]). Backends must make this a
    * nominal type (not an alias ignoring `M`) so labels of other metrics are rejected.
    */
  type Counter[M, A]
  type CounterValue[A]

  protected def CounterValues: Primitives[CounterValue]

  /** Creates the runtime instrument for a pure [[CounterDef]], or `Left` if the definition is invalid (see
    * [[MetricDef.validate]]). Validation is pure, so it happens before (and without) running `F`.
    */
  final def counter[A](definition: CounterDef[A]): Either[String, F[Counter[definition.type, A]]] =
    definition.validate.map(_ => createCounter(definition))

  /** Like [[counter]], but throws `IllegalArgumentException` on an invalid definition. */
  final def unsafeCounter[A](definition: CounterDef[A]): F[Counter[definition.type, A]] =
    counter(definition).fold(e => throw IllegalArgumentException(e), identity)

  /** Backend hook behind [[counter]]: creates the instrument for an already validated definition. */
  protected def createCounter[A](definition: CounterDef[A]): F[Counter[definition.type, A]]

  /** Records `value`; only labels declared on the counter's own definition, with values from their closed sets, are
    * accepted. `value` is converted to `A` first via [[Accepts]], e.g. kilobytes into a bytes counter.
    */
  final def add[M, A, B](counter: Counter[M, A], value: B, labels: LabelValue[M]*)(using accepts: Accepts[A, B]): F[Unit] =
    addValue(counter, accepts(value), labels*)

  final def inc[M, A](counter: Counter[M, A], labels: LabelValue[M]*)(using N: Numeric[A]): F[Unit] =
    addValue(counter, N.one, labels*)

  /** Backend hook behind [[add]]: records a value already in the counter's own type. */
  protected def addValue[M, A](counter: Counter[M, A], value: A, labels: LabelValue[M]*): F[Unit]

object CounterAlgebra:
  /** A [[CounterAlgebra]] whose counter type is known to be `C`. */
  type Aux[F[_], C[_, _]] = CounterAlgebra[F] { type Counter[M, A] = C[M, A] }
