package oac4s.blocks.keypool.alerts

import cats.effect.IO
import cats.syntax.all.*
import munit.CatsEffectSuite
import oac4s.alerts.*
import oac4s.alerts.testkit.{TestAlertRuntime, TestCounterAlgebra, TestHistogramAlgebra, TestUpDownCounterAlgebra}
import oac4s.blocks.keypool.metrics.*
import scala.concurrent.duration.*

class KeypoolAlertsSuite extends CatsEffectSuite:
  test("defaults: acquire latency, pending and create latency, grouped by pool, job and instance"):
    val alerts = KeypoolAlerts.unsafeFrom()
    assertEquals(alerts.all.map(_.id), List("keypool-acquire-latency", "keypool-pending", "keypool-create-latency"))
    assertEquals(alerts.all.map(_.groupKeys).distinct, List(List("pool.name", "job", "instance")))
    assertEquals(alerts.acquireLatency.map(_.thresholds), Some(List(Severity.Warning -> 0.1, Severity.Critical -> 0.5)))

  test("alerts can be disabled, enabled and tuned"):
    val config = KeypoolAlertsConfig(
      idPrefix = "db",
      groupBy = List(KeypoolAttributes.PoolName),
      labels = Map("team" -> "core"),
      createLatency = None,
      notReusable = Some(AlertSettings.NotReusable)
    )
    val alerts = KeypoolAlerts.unsafeFrom(config)
    assertEquals(alerts.createLatency, None)
    assertEquals(alerts.all.map(_.id), List("db-acquire-latency", "db-pending", "db-not-reusable"))
    assert(alerts.all.forall(a => a.labels == Map("team" -> "core") && a.groupKeys == List("pool.name")))

  test("invalid settings are reported"):
    val bad = KeypoolAlerts.from(KeypoolAlertsConfig(acquireLatency = Some(AlertSettings(critical = Double.NaN)), idPrefix = ""))
    assert(bad.left.exists(e => e.contains("'-acquire-latency'") && e.contains("thresholds must be finite")), bad)
    val foreign = KeypoolAlerts.from(KeypoolAlertsConfig(groupBy = List(KeypoolAttributes.ResourceState)))
    assert(foreign.left.exists(_.contains("keypool.acquire.duration has no label for groupBy keypool.resource.state")), foreign)

  test("slow acquisitions fire per pool once they last"):
    val alerts = KeypoolAlerts.unsafeFrom(KeypoolAlertsConfig(pending = None, createLatency = None))
    val pool   = List(KeypoolAcquireDuration.poolName := "db", KeypoolAcquireDuration.job := "api", KeypoolAcquireDuration.instance := "a")
    for
      rt    <- TestAlertRuntime.manual[IO](alerts.all)
      ha     = TestHistogramAlgebra[IO](rt.recorder)
      h     <- ha.unsafeHistogram(KeypoolAcquireDuration)
      tick   = (1 to 20).toList.traverse_(_ => ha.record(h, 0.2, pool*)) *> rt.advance(1.minute)
      _     <- tick.replicateA_(3)
      early <- rt.firing
      _     <- tick.replicateA_(5)
      fired <- rt.firing
    yield
      assertEquals(early, Set.empty, "pending for 5 minutes")
      assertEquals(fired, Set("keypool-acquire-latency" -> Severity.Warning))

  test("pending: average waiting requests over the window"):
    val settings = AlertSettings(critical = 10, warning = Some(1), pendingFor = None)
    val alerts   = KeypoolAlerts.unsafeFrom(KeypoolAlertsConfig(acquireLatency = None, pending = Some(settings), createLatency = None))
    for
      rt  <- TestAlertRuntime.manual[IO](alerts.all)
      ud   = TestUpDownCounterAlgebra[IO](rt.recorder)
      p   <- ud.unsafeUpDownCounter(KeypoolAcquirePending)
      _   <- ud.add(p, 3L, KeypoolAcquirePending.poolName := "db", KeypoolAcquirePending.job := "api", KeypoolAcquirePending.instance := "a")
      _   <- rt.advance(5.minutes)
      out <- rt.firing
    yield assertEquals(out, Set("keypool-pending" -> Severity.Warning))

  test("not reusable: destroyed resources per second, other reasons ignored"):
    val settings = AlertSettings(critical = 5, warning = Some(1), pendingFor = None)
    val alerts   = KeypoolAlerts.unsafeFrom(
      KeypoolAlertsConfig(acquireLatency = None, pending = None, createLatency = None, notReusable = Some(settings))
    )
    val pool = List(KeypoolResourceDestroyed.poolName := "db", KeypoolResourceDestroyed.job := "api", KeypoolResourceDestroyed.instance := "a")
    for
      rt  <- TestAlertRuntime.manual[IO](alerts.all)
      ca   = TestCounterAlgebra[IO](rt.recorder)
      c   <- ca.unsafeCounter(KeypoolResourceDestroyed)
      _   <- rt.advance(1.minute)
      // 600 in a 5 minute window: 2 per second.
      _   <- ca.add(c, 600L, (KeypoolResourceDestroyed.destroyReason := KeypoolDestroyReason.NotReusable) :: pool*)
      _   <- ca.add(c, 6000L, (KeypoolResourceDestroyed.destroyReason := KeypoolDestroyReason.IdleTimeout) :: pool*)
      _   <- rt.advance(1.minute)
      v   <- rt.value(alerts.notReusable.get)
      out <- rt.firing
    yield
      assertEqualsDouble(v.get, 2.0, 1e-9)
      assertEquals(out, Set("keypool-not-reusable" -> Severity.Warning))
