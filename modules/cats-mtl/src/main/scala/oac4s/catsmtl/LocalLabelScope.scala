package oac4s.catsmtl

import cats.{FlatMap, Functor}
import cats.mtl.Local
import oac4s.{CounterAlgebra, HistogramAlgebra}
import oac4s.context.{ContextLabels, ContextValue, ContextualCounterAlgebra, ContextualHistogramAlgebra, LabelScope}

/** [[LabelScope]] backed by a cats-mtl `Local`, e.g. `Kleisli[F, ContextLabels, *]` or an `IOLocal`-based instance.
  */
object LocalLabelScope:
  def fromLocal[F[_]: FlatMap](using L: Local[F, ContextLabels]): LabelScope[F] = new:
    def withCurrent[A](f: ContextLabels => F[A]): F[A] = FlatMap[F].flatMap(L.ask)(f)
    def scoped[A](values: ContextValue*)(fa: F[A]): F[A] = L.local(fa)(_.++(values*))

extension [F[_]: Functor, C[_, _]](alg: CounterAlgebra.Aux[F, C])
  /** Fills the metrics' shared ([[oac4s.LabelKey]]) labels from `scope` when recording. */
  def withScope(scope: LabelScope[F]): ContextualCounterAlgebra[F, C] =
    ContextualCounterAlgebra(alg, scope, [X, Y] => (fx: F[X], f: X => Y) => Functor[F].map(fx)(f))

extension [F[_]: Functor, H[_, _]](alg: HistogramAlgebra.Aux[F, H])
  /** Fills the histograms' shared ([[oac4s.LabelKey]]) labels from `scope` when recording. */
  def withScope(scope: LabelScope[F]): ContextualHistogramAlgebra[F, H] =
    ContextualHistogramAlgebra(alg, scope, [X, Y] => (fx: F[X], f: X => Y) => Functor[F].map(fx)(f))
