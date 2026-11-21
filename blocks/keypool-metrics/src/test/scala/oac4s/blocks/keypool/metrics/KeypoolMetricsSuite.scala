package oac4s.blocks.keypool.metrics

import oac4s.{CounterDef, HistogramDef, UpDownCounterDef, ValueKind}

class KeypoolMetricsSuite extends munit.FunSuite:
  test("every Otel4sMetrics instrument, valid, with its unit"):
    assertEquals(
      KeypoolMetrics.all.map(_.name),
      List(
        "keypool.resource.count",
        "keypool.acquire.pending",
        "keypool.acquire.duration",
        "keypool.resource.use.duration",
        "keypool.resource.create.duration",
        "keypool.resource.destroyed"
      )
    )
    assertEquals(KeypoolMetrics.all.map(_.validate).filter(_.isLeft), Nil)
    assertEquals(KeypoolResourceCount.effectiveUnit, Some("{resource}"))
    assertEquals(KeypoolAcquirePending.effectiveUnit, Some("{request}"))
    assertEquals(KeypoolAcquireDuration.effectiveUnit, Some("s"))

  test("instruments, value kinds and buckets follow Otel4sMetrics.Config.Defaults"):
    assert(KeypoolResourceCount.isInstanceOf[UpDownCounterDef[?]])
    assert(KeypoolAcquirePending.isInstanceOf[UpDownCounterDef[?]])
    assert(KeypoolResourceDestroyed.isInstanceOf[CounterDef[?]])
    assert(KeypoolResourceUseDuration.isInstanceOf[HistogramDef[?]])
    assertEquals(KeypoolResourceCount.kind, ValueKind.LongKind)
    assertEquals(KeypoolResourceDestroyed.kind, ValueKind.LongKind)
    val defaults = Vector(0.005, 0.01, 0.025, 0.05, 0.075, 0.1, 0.25, 0.5, 0.75, 1.0, 2.5, 5.0, 7.5, 10.0)
    assertEquals(List(KeypoolAcquireDuration, KeypoolResourceUseDuration, KeypoolResourceCreateDuration).map(_.bounds).distinct, List(defaults))

  test("labels: pool.name, state and reason enums, job and instance"):
    assertEquals(KeypoolResourceCount.labels.map(_.key), List("pool.name", "keypool.resource.state", "job", "instance"))
    assertEquals(KeypoolResourceDestroyed.labels.map(_.key), List("pool.name", "keypool.destroy.reason", "job", "instance"))
    assertEquals(KeypoolAcquireDuration.labels.map(_.key), List("pool.name", "job", "instance"))
    assert(KeypoolResourceCount.resourceState.shared.exists(_ eq KeypoolAttributes.ResourceState))
    assertEquals(KeypoolAttributes.ResourceState.codec.encodedValues, Some(List("idle", "used")))
    assertEquals(
      KeypoolAttributes.DestroyReason.codec.encodedValues,
      Some(List("idle_timeout", "max_idle", "max_per_key", "not_reusable", "pool_closed"))
    )
    assertEquals(KeypoolAttributes.PoolName.codec.values, None)
