package oac4s.context

import oac4s.{CounterAlgebra, CounterDef, LabelValue, Primitives}

/** A counter of the wrapped algebra (`C`) together with its definition. Nominal in `M`, so labels of other metrics
  * are still rejected.
  */
final class ContextualCounter[M, A, C] private[context] (
    val inner: C,
    private[context] val resolve: ContextLabels => List[LabelValue[M]]
)

/** Decorates any [[CounterAlgebra]] so that labels declared from a shared [[oac4s.LabelKey]] are filled in from
  * `scope` at recording time. Labels passed explicitly win over the scope; shared keys without a value in scope are
  * omitted.
  *
  * `C` is the counter type of the wrapped algebra; a type parameter rather than `underlying.Counter`, so counters
  * don't depend on the path of this particular instance. `mapF` is `Functor.map` for `F`, which keeps this module
  * free of a cats dependency. The `cats-effect` and `cats-mtl` modules provide `withScope` syntax that fills both in.
  */
final class ContextualCounterAlgebra[F[_], C[_, _]](
    val underlying: CounterAlgebra.Aux[F, C],
    val scope: LabelScope[F],
    mapF: [X, Y] => (F[X], X => Y) => F[Y]
) extends CounterAlgebra[F]:
  type Counter[M, A]   = ContextualCounter[M, A, C[M, A]]
  type CounterValue[A] = Unit

  // Never used: instrument creation is delegated to `underlying`.
  protected val CounterValues: Primitives[[A] =>> Unit] = new:
    def long: Unit                                 = ()
    def double: Unit                               = ()
    def contramap[A, B](fa: Unit)(f: B => A): Unit = ()

  def counter[A](definition: CounterDef[A]): F[Counter[definition.type, A]] =
    mapF(underlying.counter(definition), inner => ContextualCounter(inner, _.labelsFor(definition)))

  protected def record[M, A](counter: Counter[M, A], value: A, labels: LabelValue[M]*): F[Unit] =
    scope.withCurrent { ctx =>
      val explicit = labels.iterator.map(_.key).toSet
      val merged   = counter.resolve(ctx).filterNot(l => explicit(l.key)) ++ labels
      underlying.add(counter.inner, value, merged*)
    }
