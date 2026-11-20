package oac4s.catseffect

import cats.effect.{IO, Ref}
import munit.CatsEffectSuite
import oac4s.context.*
import oac4s.{Buckets, CounterDef, HistogramDef, LabelCodec, LabelKey, ValueKind}
import oac4s.alerts.*
import oac4s.filter.*
import oac4s.alerts.testkit.{MetricRecorder, TestAlertRuntime, TestCounterAlgebra}
import oac4s.otel4s.{Otel4sCounterAlgebra, Otel4sHistogramAlgebra}
import org.typelevel.otel4s.oteljava.testkit.metrics.MetricsTestkit
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

enum Tenant derives LabelCodec:
  case Acme, Globex

enum Route derives LabelCodec:
  case Home, Checkout

val TenantKey = LabelKey[Tenant]("tenant")
val RegionKey = LabelKey[Route]("region")

object Requests extends CounterDef[Long]("requests", ValueKind.LongKind):
  val route  = label[Route]("route")
  val tenant = label(TenantKey)

object Latency extends HistogramDef[Double]("latency", Buckets.unsafeFrom(ValueKind.DoubleKind)(0.5)):
  val route  = label[Route]("route")
  val tenant = label(TenantKey)

class IOLocalLabelScopeSuite extends CatsEffectSuite:
  type Recorded = Vector[(String, Map[String, String])]

  private def recording: IO[(MetricRecorder[IO], IO[Recorded])] =
    Ref.of[IO, Recorded](Vector.empty).map { ref =>
      val rec = new MetricRecorder[IO]:
        def now: IO[FiniteDuration] = IO.pure(Duration.Zero)
        def record(metric: String, labels: Map[String, String], delta: Double): IO[Unit] =
          ref.update(_ :+ (metric -> labels))
      (rec, ref.get)
    }

  private def setup = for
    scope         <- IOLocalLabelScope.create
    (rec, events) <- recording
    alg            = TestCounterAlgebra[IO](rec).withScope(scope)
    c             <- alg.unsafeCounter(Requests)
  yield (scope, alg, c, events)

  test("scoped values are attached, and removed again after the scope"):
    for
      (scope, alg, c, events) <- setup
      _  <- scope.scoped(TenantKey := Tenant.Acme)(alg.inc(c, Requests.route := Route.Home))
      _  <- alg.inc(c, Requests.route := Route.Home)
      ev <- events
    yield assertEquals(ev.map(_._2), Vector(
      Map("route" -> "Home", "tenant" -> "Acme"),
      Map("route" -> "Home")
    ))

  test("keys the metric did not opt in to are ignored; explicit labels win"):
    for
      (scope, alg, c, events) <- setup
      _  <- scope.scoped(TenantKey := Tenant.Acme, RegionKey := Route.Checkout)(
              alg.inc(c, Requests.tenant := Tenant.Globex))
      ev <- events
    yield assertEquals(ev.map(_._2), Vector(Map("tenant" -> "Globex")))

  test("child fibers inherit the scope; their own scopes don't leak to the parent"):
    for
      (scope, alg, c, events) <- setup
      _ <- scope.scoped(TenantKey := Tenant.Acme) {
             for
               _ <- alg.inc(c).start.flatMap(_.join)
               _ <- scope.scoped(TenantKey := Tenant.Globex)(alg.inc(c)).start.flatMap(_.join)
               _ <- alg.inc(c)
             yield ()
           }
      ev <- events
    yield assertEquals(ev.map(_._2("tenant")), Vector("Acme", "Globex", "Acme"))

  test("the scope is restored when the inner effect fails"):
    for
      (scope, alg, c, events) <- setup
      _  <- scope.scoped(TenantKey := Tenant.Acme)(IO.raiseError(new Exception("boom"))).attempt
      _  <- alg.inc(c)
      ev <- events
    yield assertEquals(ev.map(_._2), Vector(Map.empty[String, String]))

  test("alerts can filter on contextual labels"):
    val acmeTraffic = Alert.Count.unsafeFrom(
      id = "acme-traffic",
      description = "acme traffic",
      signal = Signal.count(Requests)(Requests.tenant === Tenant.Acme),
      window = 5.minutes,
      critical = 2
    )
    for
      rt    <- TestAlertRuntime.manual[IO](List(acmeTraffic))
      scope <- IOLocalLabelScope.create
      alg    = TestCounterAlgebra[IO](rt.recorder).withScope(scope)
      c     <- alg.unsafeCounter(Requests)
      _     <- alg.add(c, 10L)
      _     <- scope.scoped(TenantKey := Tenant.Globex)(alg.add(c, 10L))
      _     <- rt.advance(1.minute)
      quiet <- rt.firing
      _     <- scope.scoped(TenantKey := Tenant.Acme)(alg.add(c, 3L))
      _     <- rt.advance(1.minute)
      fires <- rt.firing
    yield
      assertEquals(quiet, Set.empty)
      assertEquals(fires, Set(("acme-traffic", Severity.Critical)))

  test("otel4s attributes include contextual labels"):
    MetricsTestkit.inMemory[IO]().use { kit =>
      for
        meter  <- kit.meterProvider.get("test")
        scope  <- IOLocalLabelScope.create
        alg     = Otel4sCounterAlgebra[IO](meter).withScope(scope)
        c      <- alg.unsafeCounter(Requests)
        _      <- scope.scoped(TenantKey := Tenant.Acme)(alg.inc(c, Requests.route := Route.Home))
        points <- kit.collectMetrics
      yield
        val pt = points.find(_.getName == "requests").get.getLongSumData.getPoints.asScala.head
        assertEquals(
          pt.getAttributes.asMap.asScala.map((k, v) => k.getKey -> v.toString).toMap,
          Map("route" -> "Home", "tenant" -> "Acme")
        )
    }

  test("otel4s histograms with a scope export the scoped labels"):
    MetricsTestkit.inMemory[IO]().use { kit =>
      for
        meter  <- kit.meterProvider.get("test")
        scope  <- IOLocalLabelScope.create
        hal     = Otel4sHistogramAlgebra[IO](meter).withScope(scope)
        h      <- hal.unsafeHistogram(Latency)
        _      <- scope.scoped(TenantKey := Tenant.Globex)(hal.record(h, 0.2, Latency.route := Route.Checkout))
        points <- kit.collectMetrics
      yield
        val pt = points.find(_.getName == "latency").get.getHistogramData.getPoints.asScala.head
        assertEquals(pt.getCount, 1L)
        assertEquals(
          pt.getAttributes.asMap.asScala.map((k, v) => k.getKey -> v.toString).toMap,
          Map("route" -> "Checkout", "tenant" -> "Globex")
        )
    }
