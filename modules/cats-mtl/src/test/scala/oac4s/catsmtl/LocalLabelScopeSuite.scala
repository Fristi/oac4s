package oac4s.catsmtl

import cats.data.Kleisli
import cats.effect.{IO, Ref}
import munit.CatsEffectSuite
import oac4s.context.*
import oac4s.{Buckets, CounterDef, HistogramDef, LabelCodec, LabelKey, ValueKind}
import oac4s.alerts.testkit.{MetricRecorder, TestCounterAlgebra, TestHistogramAlgebra}
import scala.concurrent.duration.*

enum Tenant derives LabelCodec:
  case Acme, Globex

val TenantKey = LabelKey[Tenant]("tenant")

object Requests extends CounterDef[Long]("requests", ValueKind.LongKind):
  val tenant = label(TenantKey)

object Latency extends HistogramDef[Double]("latency", Buckets.unsafeFrom(ValueKind.DoubleKind)(1.0)):
  val tenant = label(TenantKey)

class LocalLabelScopeSuite extends CatsEffectSuite:
  type F[A] = Kleisli[IO, ContextLabels, A]

  test("a Kleisli Local scopes, omits and lets explicit labels win"):
    for
      ref <- Ref.of[IO, Vector[Map[String, String]]](Vector.empty)
      rec  = new MetricRecorder[F]:
               def now: F[FiniteDuration] = Kleisli.pure(Duration.Zero)
               def record(metric: String, labels: Map[String, String], delta: Double): F[Unit] =
                 Kleisli.liftF(ref.update(_ :+ labels))
               def set(metric: String, labels: Map[String, String], value: Double): F[Unit] = record(metric, labels, value)
      scope = LocalLabelScope.fromLocal[F]
      alg   = TestCounterAlgebra[F](rec).withScope(scope)
      prog  =
        for
          c <- alg.unsafeCounter(Requests)
          _ <- alg.inc(c)
          _ <- scope.scoped(TenantKey := Tenant.Acme)(alg.inc(c))
          _ <- scope.scoped(TenantKey := Tenant.Acme)(alg.inc(c, Requests.tenant := Tenant.Globex))
          _ <- alg.inc(c)
        yield ()
      _   <- prog.run(ContextLabels.empty)
      ev  <- ref.get
    yield assertEquals(ev, Vector(
      Map.empty,
      Map("tenant" -> "Acme"),
      Map("tenant" -> "Globex"),
      Map.empty
    ))

  test("histograms pick up scoped labels on every series they record"):
    for
      ref <- Ref.of[IO, Vector[(String, Map[String, String])]](Vector.empty)
      rec  = new MetricRecorder[F]:
               def now: F[FiniteDuration] = Kleisli.pure(Duration.Zero)
               def record(metric: String, labels: Map[String, String], delta: Double): F[Unit] =
                 Kleisli.liftF(ref.update(_ :+ (metric -> labels)))
               def set(metric: String, labels: Map[String, String], value: Double): F[Unit] = record(metric, labels, value)
      scope = LocalLabelScope.fromLocal[F]
      hal   = TestHistogramAlgebra[F](rec).withScope(scope)
      prog  = hal.unsafeHistogram(Latency).flatMap(h => scope.scoped(TenantKey := Tenant.Acme)(hal.record(h, 2.0)))
      _   <- prog.run(ContextLabels.empty)
      ev  <- ref.get
    yield assertEquals(ev, Vector(
      "latency_bucket" -> Map("tenant" -> "Acme", "le" -> "+Inf"),
      "latency_sum"    -> Map("tenant" -> "Acme"),
      "latency_count"  -> Map("tenant" -> "Acme")
    ))
