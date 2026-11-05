package oac4s.catsmtl

import cats.data.Kleisli
import cats.effect.{IO, Ref}
import munit.CatsEffectSuite
import oac4s.context.*
import oac4s.{CounterDef, LabelCodec, LabelKey, ValueKind}
import oac4s.alerts.testkit.{MetricRecorder, TestCounterAlgebra}
import scala.concurrent.duration.*

enum Tenant derives LabelCodec:
  case Acme, Globex

val TenantKey = LabelKey[Tenant]("tenant")

object Requests extends CounterDef[Long]("requests", ValueKind.LongKind):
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
      scope = LocalLabelScope.fromLocal[F]
      alg   = TestCounterAlgebra[F](rec).withScope(scope)
      prog  =
        for
          c <- alg.counter(Requests)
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
