package oac4s.blocks.jvm.alerts

import cats.effect.IO
import cats.syntax.all.*
import munit.CatsEffectSuite
import oac4s.alerts.*
import oac4s.alerts.testkit.{TestAlertRuntime, TestHistogramAlgebra, TestUpDownCounterAlgebra}
import oac4s.blocks.jvm.metrics.*
import scala.concurrent.duration.*

class JvmAlertsSuite extends CatsEffectSuite:
  private val instance = List(JvmMemoryUsedAfterLastGc.job := "api", JvmMemoryUsedAfterLastGc.instance := "a")

  test("defaults: heap after GC, GC overhead and CPU, grouped by job and instance"):
    val alerts = JvmAlerts.unsafeFrom()
    assertEquals(alerts.all.map(_.id), List("jvm-heap-after-gc", "jvm-gc-overhead", "jvm-cpu"))
    assertEquals(alerts.all.map(_.groupKeys).distinct, List(List("job", "instance")))
    assertEquals(alerts.heapAfterGc.map(_.thresholds), Some(List(Severity.Warning -> 0.8, Severity.Critical -> 0.9)))

  test("alerts can be disabled, enabled and tuned"):
    val config = JvmAlertsConfig(
      idPrefix = "svc",
      groupBy = List(JvmAttributes.Job),
      labels = Map("team" -> "core"),
      cpu = None,
      fileDescriptors = Some(AlertSettings.FileDescriptors),
      threads = Some(AlertSettings(critical = 2000, warning = Some(1000)))
    )
    val alerts = JvmAlerts.unsafeFrom(config)
    assertEquals(alerts.cpu, None)
    assertEquals(alerts.all.map(_.id), List("svc-heap-after-gc", "svc-gc-overhead", "svc-file-descriptors", "svc-threads"))
    assert(alerts.all.forall(a => a.labels == Map("team" -> "core") && a.groupKeys == List("job")))

  test("invalid settings are reported"):
    val bad = JvmAlerts.from(JvmAlertsConfig(gcOverhead = Some(AlertSettings(critical = Double.NaN)), idPrefix = ""))
    assert(bad.left.exists(e => e.contains("'-gc-overhead'") && e.contains("thresholds must be finite")), bad)
    val foreign = JvmAlerts.from(JvmAlertsConfig(groupBy = List(JvmAttributes.MemoryPoolName)))
    assert(foreign.left.exists(_.contains("jvm.cpu.recent_utilization has no label for groupBy jvm.memory.pool.name")), foreign)

  test("heap after GC fires per instance once the heap stays full"):
    val alerts = JvmAlerts.unsafeFrom(JvmAlertsConfig(gcOverhead = None, cpu = None))
    for
      rt    <- TestAlertRuntime.manual[IO](alerts.all)
      ud     = TestUpDownCounterAlgebra[IO](rt.recorder)
      used  <- ud.unsafeUpDownCounter(JvmMemoryUsedAfterLastGc)
      limit <- ud.unsafeUpDownCounter(JvmMemoryLimit)
      heap   = JvmMemoryType.Heap
      _     <- ud.add(used, 850L, (JvmMemoryUsedAfterLastGc.memoryType := heap) :: (JvmMemoryUsedAfterLastGc.memoryPoolName := "G1 Old Gen") :: instance*)
      _     <- ud.add(used, 10L, (JvmMemoryUsedAfterLastGc.memoryType := heap) :: (JvmMemoryUsedAfterLastGc.memoryPoolName := "G1 Eden Space") :: instance*)
      _     <- ud.add(limit, 1000L, JvmMemoryLimit.memoryType := heap, JvmMemoryLimit.memoryPoolName := "G1 Old Gen", JvmMemoryLimit.job := "api", JvmMemoryLimit.instance := "a")
      _     <- rt.advance(2.minutes)
      early <- rt.firing
      _     <- rt.advance(5.minutes)
      fired <- rt.firing
      ratio <- rt.value(alerts.heapAfterGc.get)
    yield
      assertEquals(early, Set.empty, "pending for 5 minutes")
      assertEquals(fired, Set("jvm-heap-after-gc" -> Severity.Warning))
      assertEqualsDouble(ratio.get, 0.86, 1e-9)

  test("GC overhead: seconds of collections per second of the window"):
    val settings = AlertSettings(critical = 0.25, warning = Some(0.1), pendingFor = None)
    val alerts   = JvmAlerts.unsafeFrom(JvmAlertsConfig(heapAfterGc = None, gcOverhead = Some(settings), cpu = None))
    val gc     = List(JvmGcDuration.gcName := "G1 Young Generation", JvmGcDuration.job := "api", JvmGcDuration.instance := "a")
    for
      rt  <- TestAlertRuntime.manual[IO](alerts.all)
      ha   = TestHistogramAlgebra[IO](rt.recorder)
      h   <- ha.unsafeHistogram(JvmGcDuration)
      _   <- rt.advance(1.minute)
      // 90s of pauses in a 5 minute window: 30% of the time in GC.
      _   <- (1 to 9).toList.traverse_(_ => ha.record(h, 10.0, gc*))
      _   <- rt.advance(1.minute)
      v   <- rt.value(alerts.gcOverhead.get)
      out <- rt.firing
    yield
      assertEqualsDouble(v.get, 0.3, 1e-9)
      assertEquals(out, Set("jvm-gc-overhead" -> Severity.Warning, "jvm-gc-overhead" -> Severity.Critical))
