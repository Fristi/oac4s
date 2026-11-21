package oac4s.blocks.jvm.metrics

import oac4s.{CounterDef, GaugeDef, HistogramDef, UpDownCounterDef, ValueKind}

class JvmMetricsSuite extends munit.FunSuite:
  test("every semconv JVM metric, valid, with its unit"):
    assertEquals(JvmMetrics.all.size, 14)
    assertEquals(JvmMetrics.all.map(_.validate).filter(_.isLeft), Nil)
    assertEquals(JvmMemoryUsed.name, "jvm.memory.used")
    assertEquals(JvmMemoryUsed.effectiveUnit, Some("By"))
    assertEquals(JvmGcDuration.effectiveUnit, Some("s"))
    assertEquals(JvmCpuRecentUtilization.effectiveUnit, Some("1"))

  test("instruments and value kinds follow the model"):
    assert(JvmMemoryUsed.isInstanceOf[UpDownCounterDef[?]])
    assert(JvmClassLoaded.isInstanceOf[CounterDef[?]])
    assert(JvmCpuRecentUtilization.isInstanceOf[GaugeDef[?]])
    assert(JvmGcDuration.isInstanceOf[HistogramDef[?]])
    assertEquals(JvmMemoryUsed.kind, ValueKind.LongKind)
    assertEquals(JvmCpuTime.kind, ValueKind.DoubleKind)
    assertEquals(JvmGcDuration.bounds, Vector(0.01, 0.1, 1.0, 10.0))

  test("labels share the attribute keys; string attributes are open, enums closed"):
    assertEquals(JvmMemoryUsed.labels.map(_.key), List("jvm.memory.type", "jvm.memory.pool.name", "job", "instance"))
    assert(JvmMemoryUsed.memoryType.shared.exists(_ eq JvmAttributes.MemoryType))
    assertEquals(JvmAttributes.MemoryType.codec.encodedValues, Some(List("heap", "non_heap")))
    assertEquals(JvmAttributes.ThreadDaemon.codec.encodedValues, Some(List("false", "true")))
    assertEquals(JvmAttributes.GcName.codec.values, None)
    assertEquals(JvmGcDuration.labels.map(_.key), List("jvm.gc.name", "jvm.gc.action", "job", "instance"), "opt-in jvm.gc.cause is left out")
    assertEquals(JvmMemoryUsed.maxSeries, None)
