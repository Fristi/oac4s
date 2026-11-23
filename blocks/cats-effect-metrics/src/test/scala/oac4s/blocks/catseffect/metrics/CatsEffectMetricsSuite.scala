package oac4s.blocks.catseffect.metrics

import oac4s.{CounterDef, GaugeDef, UpDownCounterDef, ValueKind}

class CatsEffectMetricsSuite extends munit.FunSuite:
  test("every IORuntimeMetrics instrument, valid, Long valued"):
    assertEquals(CatsEffectMetrics.all.size, 22)
    assert(CatsEffectMetrics.all.forall(_.name.startsWith("cats.effect.runtime.")))
    assertEquals(CatsEffectMetrics.all.map(_.validate).filter(_.isLeft), Nil)
    assertEquals(CatsEffectMetrics.all.map(_.kind).distinct, List(ValueKind.LongKind))
    assertEquals(CatsEffectRuntimeCpuStarvationCount.effectiveUnit, None)
    assertEquals(CatsEffectRuntimeCpuStarvationClockDriftCurrent.effectiveUnit, Some("ms"))
    assertEquals(CatsEffectRuntimeWstpWorkerThreadIdleDuration.effectiveUnit, Some("ns"))

  test("instruments follow the otel4s observable instruments"):
    assert(CatsEffectRuntimeCpuStarvationCount.isInstanceOf[CounterDef[?]])
    assert(CatsEffectRuntimeCpuStarvationClockDriftMax.isInstanceOf[GaugeDef[?]])
    assert(CatsEffectRuntimeWstpComputeFiberSuspendedCount.isInstanceOf[GaugeDef[?]])
    assert(CatsEffectRuntimeWstpWorkerLocalqueueFiberEnqueuedCount.isInstanceOf[UpDownCounterDef[?]])
    assert(CatsEffectRuntimeWstpWorkerLocalqueueFiberStealAttemptCount.isInstanceOf[CounterDef[?]])
    assert(CatsEffectRuntimeWstpWorkerTimerheapNextDue.isInstanceOf[GaugeDef[?]])
    assertEquals(CatsEffectRuntimeWstpWorkerLocalqueueFiberStealAttemptCount.name, "cats.effect.runtime.wstp.worker.localqueue.fiber.steal_attempt.count")

  test("labels: pool, worker and event enums, job and instance"):
    assertEquals(CatsEffectRuntimeCpuStarvationCount.labels.map(_.key), List("job", "instance"))
    assertEquals(CatsEffectRuntimeWstpComputeThreadCount.labels.map(_.key), List("pool.id", "job", "instance"))
    assertEquals(CatsEffectRuntimeWstpWorkerThreadEventCount.labels.map(_.key), List("pool.id", "worker.index", "thread.event", "job", "instance"))
    assertEquals(
      CatsEffectRuntimeWstpWorkerPollerOperationCount.labels.map(_.key),
      List("pool.id", "worker.index", "poller.operation", "poller.operation.status", "job", "instance")
    )
    assertEquals(CatsEffectAttributes.ThreadEvent.codec.encodedValues, Some(List("parked", "polled", "blocked", "respawn")))
    assertEquals(CatsEffectAttributes.TimerState.codec.encodedValues, Some(List("executed", "scheduled", "canceled")))
    assertEquals(CatsEffectAttributes.PollerOperation.codec.encodedValues, Some(List("accept", "connect", "read", "write")))
    assertEquals(CatsEffectAttributes.PollerOperationStatus.codec.encodedValues, Some(List("submitted", "succeeded", "errored", "canceled")))
    assertEquals(CatsEffectAttributes.WorkerIndex.codec.values, None)
