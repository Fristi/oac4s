package oac4s.context

import oac4s.{
  CounterAlgebra, CounterDef, GaugeAlgebra, GaugeDef, HistogramAlgebra, HistogramDef, LabelValue, Primitives,
  UpDownCounterAlgebra, UpDownCounterDef
}

/** A counter of the wrapped algebra (`C`) together with its definition. Nominal in `M`, so labels of other metrics
  * are still rejected.
  */
final class ContextualCounter[M, A, C] private[context] (
    val inner: C,
    private[context] val resolve: ContextLabels => List[LabelValue[M]]
)

/** A histogram of the wrapped algebra (`H`) together with its definition. Nominal in `M`. */
final class ContextualHistogram[M, A, H] private[context] (
    val inner: H,
    private[context] val resolve: ContextLabels => List[LabelValue[M]]
)

/** A gauge of the wrapped algebra (`G`) together with its definition. Nominal in `M`. */
final class ContextualGauge[M, A, G] private[context] (
    val inner: G,
    private[context] val resolve: ContextLabels => List[LabelValue[M]]
)

/** An up-down counter of the wrapped algebra (`U`) together with its definition. Nominal in `M`. */
final class ContextualUpDownCounter[M, A, U] private[context] (
    val inner: U,
    private[context] val resolve: ContextLabels => List[LabelValue[M]]
)

private[context] object Merge:
  /** Labels from the scope, minus those passed explicitly, followed by the explicit ones (explicit wins). */
  def apply[M](fromScope: List[LabelValue[M]], explicit: Seq[LabelValue[M]]): Seq[LabelValue[M]] =
    val keys = explicit.iterator.map(_.key).toSet
    fromScope.filterNot(l => keys(l.key)) ++ explicit

  // Never used: instrument creation is delegated to the wrapped algebra.
  val noValues: Primitives[[A] =>> Unit] = new:
    def long: Unit                                 = ()
    def double: Unit                               = ()
    def contramap[A, B](fa: Unit)(f: B => A): Unit = ()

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

  protected val CounterValues: Primitives[[A] =>> Unit] = Merge.noValues

  protected def createCounter[A](definition: CounterDef[A]): F[Counter[definition.type, A]] =
    // `counter` already validated the definition.
    mapF(underlying.unsafeCounter(definition), inner => ContextualCounter(inner, _.labelsFor(definition)))

  protected def addValue[M, A](counter: Counter[M, A], value: A, labels: LabelValue[M]*): F[Unit] =
    scope.withCurrent(ctx => underlying.add(counter.inner, value, Merge(counter.resolve(ctx), labels)*))

/** The [[HistogramAlgebra]] counterpart of [[ContextualCounterAlgebra]], with the same label-merging rules. */
final class ContextualHistogramAlgebra[F[_], H[_, _]](
    val underlying: HistogramAlgebra.Aux[F, H],
    val scope: LabelScope[F],
    mapF: [X, Y] => (F[X], X => Y) => F[Y]
) extends HistogramAlgebra[F]:
  type Histogram[M, A]   = ContextualHistogram[M, A, H[M, A]]
  type HistogramValue[A] = Unit

  protected val HistogramValues: Primitives[[A] =>> Unit] = Merge.noValues

  protected def createHistogram[A](definition: HistogramDef[A]): F[Histogram[definition.type, A]] =
    // `histogram` already validated the definition.
    mapF(underlying.unsafeHistogram(definition), inner => ContextualHistogram(inner, _.labelsFor(definition)))

  protected def recordValue[M, A](histogram: Histogram[M, A], value: A, labels: LabelValue[M]*): F[Unit] =
    scope.withCurrent(ctx => underlying.record(histogram.inner, value, Merge(histogram.resolve(ctx), labels)*))

/** The [[GaugeAlgebra]] counterpart of [[ContextualCounterAlgebra]], with the same label-merging rules. */
final class ContextualGaugeAlgebra[F[_], G[_, _]](
    val underlying: GaugeAlgebra.Aux[F, G],
    val scope: LabelScope[F],
    mapF: [X, Y] => (F[X], X => Y) => F[Y]
) extends GaugeAlgebra[F]:
  type Gauge[M, A]   = ContextualGauge[M, A, G[M, A]]
  type GaugeValue[A] = Unit

  protected val GaugeValues: Primitives[[A] =>> Unit] = Merge.noValues

  protected def createGauge[A](definition: GaugeDef[A]): F[Gauge[definition.type, A]] =
    // `gauge` already validated the definition.
    mapF(underlying.unsafeGauge(definition), inner => ContextualGauge(inner, _.labelsFor(definition)))

  protected def recordValue[M, A](gauge: Gauge[M, A], value: A, labels: LabelValue[M]*): F[Unit] =
    scope.withCurrent(ctx => underlying.record(gauge.inner, value, Merge(gauge.resolve(ctx), labels)*))

/** The [[UpDownCounterAlgebra]] counterpart of [[ContextualCounterAlgebra]], with the same label-merging rules. */
final class ContextualUpDownCounterAlgebra[F[_], U[_, _]](
    val underlying: UpDownCounterAlgebra.Aux[F, U],
    val scope: LabelScope[F],
    mapF: [X, Y] => (F[X], X => Y) => F[Y]
) extends UpDownCounterAlgebra[F]:
  type UpDownCounter[M, A]   = ContextualUpDownCounter[M, A, U[M, A]]
  type UpDownCounterValue[A] = Unit

  protected val UpDownCounterValues: Primitives[[A] =>> Unit] = Merge.noValues

  protected def createUpDownCounter[A](definition: UpDownCounterDef[A]): F[UpDownCounter[definition.type, A]] =
    // `upDownCounter` already validated the definition.
    mapF(underlying.unsafeUpDownCounter(definition), inner => ContextualUpDownCounter(inner, _.labelsFor(definition)))

  protected def addValue[M, A](counter: UpDownCounter[M, A], value: A, labels: LabelValue[M]*): F[Unit] =
    scope.withCurrent(ctx => underlying.add(counter.inner, value, Merge(counter.resolve(ctx), labels)*))
