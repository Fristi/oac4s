package oac4s.blocks.catseffect.alerts

import cats.effect.IO
import munit.CatsEffectSuite
import oac4s.alerts.*
import oac4s.alerts.testkit.{TestAlertRuntime, TestCounterAlgebra, TestGaugeAlgebra}
import oac4s.blocks.catseffect.metrics.*
import scala.concurrent.duration.*

class CatsEffectAlertsSuite extends CatsEffectSuite:
  test("defaults: CPU starvation and clock drift, grouped by job and instance"):
    val alerts = CatsEffectAlerts.unsafeFrom()
    assertEquals(alerts.all.map(_.id), List("cats-effect-cpu-starvation", "cats-effect-clock-drift"))
    assertEquals(alerts.all.map(_.groupKeys).distinct, List(List("job", "instance")))
    assertEquals(alerts.clockDrift.map(_.thresholds), Some(List(Severity.Warning -> 100.0, Severity.Critical -> 1000.0)))

  test("alerts can be disabled, enabled and tuned"):
    val config = CatsEffectAlertsConfig(
      idPrefix = "ce",
      groupBy = List(CatsEffectAttributes.Job),
      labels = Map("team" -> "core"),
      clockDrift = None,
      blockedThreads = Some(AlertSettings.BlockedThreads),
      suspendedFibers = Some(AlertSettings.SuspendedFibers)
    )
    val alerts = CatsEffectAlerts.unsafeFrom(config)
    assertEquals(alerts.clockDrift, None)
    assertEquals(alerts.all.map(_.id), List("ce-cpu-starvation", "ce-blocked-threads", "ce-suspended-fibers"))
    assert(alerts.all.forall(a => a.labels == Map("team" -> "core") && a.groupKeys == List("job")))

  test("invalid settings are reported"):
    val bad = CatsEffectAlerts.from(CatsEffectAlertsConfig(cpuStarvation = Some(AlertSettings(critical = Double.NaN)), idPrefix = ""))
    assert(bad.left.exists(e => e.contains("'-cpu-starvation'") && e.contains("thresholds must be finite")), bad)
    val pool = CatsEffectAlerts.from(CatsEffectAlertsConfig(groupBy = List(CatsEffectAttributes.PoolId)))
    assert(pool.left.exists(_.contains("cats.effect.runtime.cpu.starvation.count has no label for groupBy pool.id")), pool)

  test("CPU starvation: events in the window, firing right away"):
    val alerts = CatsEffectAlerts.unsafeFrom(CatsEffectAlertsConfig(clockDrift = None))
    val app    = List(CatsEffectRuntimeCpuStarvationCount.job := "api", CatsEffectRuntimeCpuStarvationCount.instance := "a")
    for
      rt    <- TestAlertRuntime.manual[IO](alerts.all)
      ca     = TestCounterAlgebra[IO](rt.recorder)
      c     <- ca.unsafeCounter(CatsEffectRuntimeCpuStarvationCount)
      _     <- rt.advance(1.minute)
      _     <- ca.add(c, 1L, app*)
      _     <- rt.advance(1.minute)
      once  <- rt.firing
      _     <- ca.add(c, 2L, app*)
      _     <- rt.advance(1.minute)
      fired <- rt.firing
    yield
      assertEquals(once, Set.empty, "a single starvation is tolerated")
      assertEquals(fired, Set("cats-effect-cpu-starvation" -> Severity.Warning))

  test("clock drift: a sustained drift fires once it lasts"):
    val alerts = CatsEffectAlerts.unsafeFrom(CatsEffectAlertsConfig(cpuStarvation = None))
    val app    = List(CatsEffectRuntimeCpuStarvationClockDriftCurrent.job := "api", CatsEffectRuntimeCpuStarvationClockDriftCurrent.instance := "a")
    for
      rt    <- TestAlertRuntime.manual[IO](alerts.all)
      ga     = TestGaugeAlgebra[IO](rt.recorder)
      g     <- ga.unsafeGauge(CatsEffectRuntimeCpuStarvationClockDriftCurrent)
      tick   = ga.record(g, 250L, app*) *> rt.advance(1.minute)
      _     <- tick.replicateA_(3)
      early <- rt.firing
      _     <- tick.replicateA_(5)
      fired <- rt.firing
    yield
      assertEquals(early, Set.empty, "pending for 5 minutes")
      assertEquals(fired, Set("cats-effect-clock-drift" -> Severity.Warning))

  test("suspended fibers: average over the window"):
    val settings = AlertSettings(critical = 100, warning = Some(10), pendingFor = None)
    val alerts   = CatsEffectAlerts.unsafeFrom(CatsEffectAlertsConfig(cpuStarvation = None, clockDrift = None, suspendedFibers = Some(settings)))
    val m        = CatsEffectRuntimeWstpComputeFiberSuspendedCount
    for
      rt  <- TestAlertRuntime.manual[IO](alerts.all)
      ga   = TestGaugeAlgebra[IO](rt.recorder)
      g   <- ga.unsafeGauge(m)
      _   <- ga.record(g, 500L, m.poolId := "0", m.job := "api", m.instance := "a")
      _   <- rt.advance(5.minutes)
      out <- rt.firing
    yield assertEquals(out, Set("cats-effect-suspended-fibers" -> Severity.Warning, "cats-effect-suspended-fibers" -> Severity.Critical))
