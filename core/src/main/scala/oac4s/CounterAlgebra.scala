package oac4s

trait CounterAlgebra[F[_]]:
  /** Backend instrument for the metric `M` (the singleton type of its [[CounterDef]]). Backends must make this a
    * nominal type (not an alias ignoring `M`) so labels of other metrics are rejected.
    */
  type Counter[M, A]
  type CounterValue[A]

  protected def CounterValues: Primitives[CounterValue]

  /** Creates the runtime instrument for a pure [[CounterDef]]. */
  def counter[A](definition: CounterDef[A]): F[Counter[definition.type, A]]

  /** Records `value`; only labels declared on the counter's own definition, with values from their closed sets, are
    * accepted.
    */
  def add[M, A](counter: Counter[M, A], value: A, labels: LabelValue[M]*): F[Unit]

  final def inc[M, A](counter: Counter[M, A], labels: LabelValue[M]*)(using N: Numeric[A]): F[Unit] =
    add(counter, N.one, labels*)

object CounterAlgebra:
  /** A [[CounterAlgebra]] whose counter type is known to be `C`. */
  type Aux[F[_], C[_, _]] = CounterAlgebra[F] { type Counter[M, A] = C[M, A] }
