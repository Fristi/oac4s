package oac4s.catseffect

import cats.Functor
import cats.effect.{IO, IOLocal}
import oac4s.{CounterAlgebra, GaugeAlgebra, HistogramAlgebra, UpDownCounterAlgebra}
import oac4s.context.{
  ContextLabels, ContextValue, ContextualCounterAlgebra, ContextualGaugeAlgebra, ContextualHistogramAlgebra,
  ContextualUpDownCounterAlgebra, LabelScope
}

/** [[LabelScope]] backed by an `IOLocal`: child fibers inherit the scope of their parent at fork time, and changes
  * made in a fiber never leak to its parent or siblings.
  */
object IOLocalLabelScope:
  def create: IO[LabelScope[IO]] = IOLocal(ContextLabels.empty).map(fromIOLocal)

  def fromIOLocal(local: IOLocal[ContextLabels]): LabelScope[IO] = new:
    def withCurrent[A](f: ContextLabels => IO[A]): IO[A] = local.get.flatMap(f)

    def scoped[A](values: ContextValue*)(fa: IO[A]): IO[A] =
      IO.uncancelable { poll =>
        local.get.flatMap(prev => local.set(prev.++(values*)) *> poll(fa).guarantee(local.set(prev)))
      }

extension [F[_]: Functor, C[_, _]](alg: CounterAlgebra.Aux[F, C])
  /** Fills the metrics' shared ([[oac4s.LabelKey]]) labels from `scope` when recording. */
  def withScope(scope: LabelScope[F]): ContextualCounterAlgebra[F, C] =
    ContextualCounterAlgebra(alg, scope, [X, Y] => (fx: F[X], f: X => Y) => Functor[F].map(fx)(f))

extension [F[_]: Functor, H[_, _]](alg: HistogramAlgebra.Aux[F, H])
  /** Fills the histograms' shared ([[oac4s.LabelKey]]) labels from `scope` when recording. */
  def withScope(scope: LabelScope[F]): ContextualHistogramAlgebra[F, H] =
    ContextualHistogramAlgebra(alg, scope, [X, Y] => (fx: F[X], f: X => Y) => Functor[F].map(fx)(f))

extension [F[_]: Functor, G[_, _]](alg: GaugeAlgebra.Aux[F, G])
  /** Fills the gauges' shared ([[oac4s.LabelKey]]) labels from `scope` when recording. */
  def withScope(scope: LabelScope[F]): ContextualGaugeAlgebra[F, G] =
    ContextualGaugeAlgebra(alg, scope, [X, Y] => (fx: F[X], f: X => Y) => Functor[F].map(fx)(f))

extension [F[_]: Functor, U[_, _]](alg: UpDownCounterAlgebra.Aux[F, U])
  /** Fills the up-down counters' shared ([[oac4s.LabelKey]]) labels from `scope` when recording. */
  def withScope(scope: LabelScope[F]): ContextualUpDownCounterAlgebra[F, U] =
    ContextualUpDownCounterAlgebra(alg, scope, [X, Y] => (fx: F[X], f: X => Y) => Functor[F].map(fx)(f))
