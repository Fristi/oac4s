package oac4s.semconv

import java.nio.file.Path

class SemconvSuite extends munit.FunSuite:
  private val jvmDir = Path.of(sys.props("user.dir")).resolve("../blocks/jvm-metrics/semconv")
  private val jvm    = SemconvParser.parse(List(jvmDir.resolve("metrics.yaml"), jvmDir.resolve("registry.yaml")))

  private val registry =
    """groups:
      |  - id: registry.demo
      |    type: attribute_group
      |    attributes:
      |      - id: demo.kind
      |        type:
      |          members:
      |            - id: fast
      |              value: "fast"
      |              brief: "Fast."
      |            - id: very_slow
      |              value: "very_slow"
      |            - id: old
      |              value: "old"
      |              deprecated: "gone"
      |        brief: Kind.
      |        stability: stable
      |      - id: demo.name
      |        type: string
      |        brief: Name.
      |        stability: stable
      |      - id: demo.count
      |        type: int
      |        stability: stable
      |      - id: demo.type
      |        type: boolean
      |        brief: Typed.
      |        stability: stable
      |      - id: demo.experimental
      |        type: string
      |        stability: development
      |  - id: attributes.demo
      |    type: attribute_group
      |    attributes:
      |      - ref: demo.kind
      |        requirement_level: required
      |""".stripMargin

  private def metric(name: String, instrument: String, extra: String = "") =
    s"""  - id: metric.$name
       |    type: metric
       |    metric_name: $name
       |    instrument: $instrument
       |    unit: "s"
       |    brief: "About $name."
       |    stability: stable
       |$extra""".stripMargin

  private val metrics =
    "groups:\n" +
      metric("demo.calls", "counter", """    extends: attributes.demo
                                         |    attributes:
                                         |      - ref: demo.name
                                         |        brief: The callee.
                                         |      - ref: demo.type
                                         |        requirement_level:
                                         |          conditionally_required: if known
                                         |      - ref: demo.count
                                         |        requirement_level: opt_in
                                         |      - ref: demo.experimental
                                         |""".stripMargin) +
      metric("demo.latency", "histogram", "    annotations:\n      code_generation:\n        metric_value_type: double\n") +
      metric("demo.size", "histogram", "    annotations:\n      code_generation:\n        metric_value_type: int\n") +
      metric("demo.old", "counter", "    deprecated:\n      reason: obsoleted\n") +
      metric("demo.dev", "gauge", "").replace("stability: stable", "stability: development")

  private val config = GeneratorConfig(
    pkg = "demo.gen",
    prefix = "Demo",
    stripAttributePrefix = "demo.",
    histogramBuckets = Map("demo.latency" -> Seq(0.1, 1), "demo.size" -> Seq(100, 1000)),
    extraLabels = List("job")
  )

  private def parsed = SemconvParser.parseStrings(List(metrics, registry)).fold(e => fail(e), identity)

  test("the JVM model: every metric, with attributes from extends and refs"):
    val ms = jvm.fold(e => fail(e), identity)
    assertEquals(ms.size, 14)
    val used = ms.find(_.name == "jvm.memory.used").get
    assertEquals(used.instrument, Instrument.UpDownCounter)
    assertEquals(used.unit, Some("By"))
    assertEquals(used.valueType, Some(ValueType.Int))
    assertEquals(used.attributes.map(_.attribute.id), List("jvm.memory.type", "jvm.memory.pool.name"))
    val gc = ms.find(_.name == "jvm.gc.duration").get
    assertEquals(gc.attributes.map(a => a.attribute.id -> a.requirementLevel), List("jvm.gc.name" -> "recommended", "jvm.gc.action" -> "recommended", "jvm.gc.cause" -> "opt_in"))

  test("the JVM model renders, leaving out opt-in attributes"):
    val code = jvm.flatMap(ScalaRenderer.render(_, config.copy(pkg = "jvm", prefix = "Jvm", stripAttributePrefix = "jvm.", histogramBuckets = Map("jvm.gc.duration" -> Seq(0.01, 0.1, 1, 10))))).fold(e => fail(e), identity)
    assert(code.contains("""object JvmGcDuration extends HistogramDef[Double]("jvm.gc.duration", Buckets.unsafeFrom(ValueKind.DoubleKind)(0.01, 0.1, 1.0, 10.0)"""), code)
    assert(!code.contains("jvm.gc.cause"), code)
    assert(code.contains("""val MemoryPoolName: LabelKey[String] = LabelKey("jvm.memory.pool.name")"""), code)

  test("labels: required, recommended and conditionally required attributes; enums, strings, booleans"):
    val code = ScalaRenderer.render(parsed, config).fold(e => fail(e), identity)
    assert(code.contains("package demo.gen"), code)
    assert(code.contains("enum DemoKind(val labelValue: String) extends StringValued derives LabelCodec:"), code)
    assert(code.contains("""  /** Fast. */
                           |  case Fast extends DemoKind("fast")""".stripMargin), code)
    assert(code.contains("""case VerySlow extends DemoKind("very_slow")"""), code)
    assert(!code.contains("\"old\""), "deprecated members are left out")
    assert(code.contains("""val Kind: LabelKey[DemoKind] = LabelKey("demo.kind")"""), code)
    assert(code.contains("""val Name: LabelKey[String] = LabelKey("demo.name")"""), code)
    assert(code.contains("""val Type: LabelKey[Boolean] = LabelKey("demo.type")"""), code)
    assert(code.contains("""val Job: LabelKey[String] = LabelKey("job")"""), code)
    assert(code.contains("""object DemoCalls extends CounterDef[Long]("demo.calls", ValueKind.LongKind, Some("About demo.calls."), Some("s")):"""), code)
    // `name`, `type` and `kind` clash with MetricDef members or keywords; a metric's own brief wins.
    assert(code.contains("""  /** The callee. */
                           |  val nameLabel = label(DemoAttributes.Name)""".stripMargin), code)
    assert(code.contains("  val typeLabel = label(DemoAttributes.Type)"), code)
    assert(code.contains("  val kindLabel = label(DemoAttributes.Kind)"), code)
    assert(code.contains("  val job = label(DemoAttributes.Job)"), code)
    assert(!code.contains("demo.count"), "opt-in attributes are left out")
    assert(!code.contains("demo.experimental"), "development attributes are left out")

  test("histograms take the configured buckets, as Long for int values"):
    val code = ScalaRenderer.render(parsed, config).fold(e => fail(e), identity)
    assert(code.contains("""HistogramDef[Double]("demo.latency", Buckets.unsafeFrom(ValueKind.DoubleKind)(0.1, 1.0)"""), code)
    assert(code.contains("""HistogramDef[Long]("demo.size", Buckets.unsafeFrom(ValueKind.LongKind)(100L, 1000L)"""), code)
    val missing = ScalaRenderer.render(parsed, config.copy(histogramBuckets = Map("demo.latency" -> Seq(1))))
    assert(missing.left.exists(_.contains("histogram 'demo.size' needs bucket boundaries")), missing)
    val unordered = ScalaRenderer.render(parsed, config.copy(histogramBuckets = config.histogramBuckets.updated("demo.latency", Seq(1, 0.5))))
    assert(unordered.left.exists(_.contains("strictly increasing")), unordered)
    val fractional = ScalaRenderer.render(parsed, config.copy(histogramBuckets = config.histogramBuckets.updated("demo.size", Seq(0.5))))
    assert(fractional.left.exists(_.contains("whole bucket boundaries")), fractional)

  test("deprecated and filtered metrics are left out, and Metrics.all lists the rest"):
    val code = ScalaRenderer.render(parsed, config).fold(e => fail(e), identity)
    assert(!code.contains("demo.old") && !code.contains("demo.dev"), code)
    assert(code.contains("val all: List[MetricDef[?]] = List(\n    DemoCalls,\n    DemoLatency,\n    DemoSize\n  )"), code)
    val dev = ScalaRenderer.render(parsed, config.copy(stability = Set("stable", "development"), metrics = Some(Set("demo.dev"))))
    assert(dev.exists(_.contains("""object DemoDev extends GaugeDef[Double]("demo.dev", ValueKind.DoubleKind""")), dev)
    val unknown = ScalaRenderer.render(parsed, config.copy(metrics = Some(Set("demo.calls", "demo.nope"))))
    assert(unknown.left.exists(_.contains("unknown metrics: demo.nope")), unknown)

  test("unsupported attribute types fail unless left out"):
    val withInt = ScalaRenderer.render(parsed, config.copy(requirementLevels = config.requirementLevels + "opt_in"))
    assert(withInt.left.exists(_.contains("demo.calls: attribute 'demo.count' has type 'int'")), withInt)

  test("invalid models are reported"):
    val badRef = SemconvParser.parseStrings(List("groups:\n" + metric("x", "counter", "    attributes:\n      - ref: nope\n")))
    assert(badRef.left.exists(_.contains("metric 'metric.x': unknown attribute ref 'nope'")), badRef)
    val badInstrument = SemconvParser.parseStrings(List("groups:\n" + metric("x", "summary")))
    assert(badInstrument.left.exists(_.contains("unsupported instrument 'summary'")), badInstrument)
    assert(SemconvParser.parseStrings(List("groups: [")).left.exists(_.contains("invalid YAML")))

  test("names and literals"):
    assertEquals(ScalaRenderer.pascal("jvm.memory.used_after_last_gc"), "JvmMemoryUsedAfterLastGc")
    assertEquals(ScalaRenderer.pascal("2xx"), "N2xx")
    assertEquals(ScalaRenderer.lit("a\"b\\c\n"), "\"a\\\"b\\\\c\\n\"")
