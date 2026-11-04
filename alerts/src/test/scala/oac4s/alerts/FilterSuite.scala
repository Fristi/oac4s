package oac4s.alerts

import oac4s.{CounterDef, LabelCodec, StringValued, ValueKind}
import scala.concurrent.duration.*

enum Status(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok     extends Status("ok")
  case Failed extends Status("failed")

enum Provider derives LabelCodec:
  case Stripe, Adyen

enum Channel derives LabelCodec:
  case Web, Mobile, Api

enum Region:
  case Eu, Us

object Orders extends CounterDef[Long]("orders", ValueKind.LongKind):
  val status  = label[Status]("status")
  val channel = label[Channel]("channel")

object Payments extends CounterDef[Long]("payments", ValueKind.LongKind):
  val provider = label[Provider]("provider")

class FilterSuite extends munit.FunSuite:
  test("labels are registered in declaration order"):
    assertEquals(Orders.labels.map(_.key), List("status", "channel"))

  test("filters flatten to atoms with encoded values"):
    val f = Orders.status === Status.Failed && Orders.channel =!= Channel.Web && Filter.All()
    assertEquals(f.atoms.map(_.toString), List("Eq(LabelValue(status,failed))", "NotEq(LabelValue(channel,Web))"))

  test("StringValued enums use their explicit value, plain enums use the case name"):
    assertEquals((Orders.status := Status.Ok).toPair, "status" -> "ok")
    assertEquals((Payments.provider := Provider.Adyen).toPair, "provider" -> "Adyen")
    assertEquals(Orders.status.codec.encodedValues, List("ok", "failed"))
    assertEquals(Orders.channel.codec.values, List(Channel.Web, Channel.Mobile, Channel.Api))

  test("cardinality upper bound is known statically"):
    // (2 statuses + absent) * (3 channels + absent)
    assertEquals(Orders.maxSeries, BigInt(12))
    assertEquals(Payments.maxSeries, BigInt(3))

  test("thresholds are ordered warning then critical"):
    val a = Alert.Count.unsafeFrom("x", "x", Signal.count(Orders)(Orders.status === Status.Failed), 5.minutes, critical = 10, warning = Some(5))
    assertEquals(a.thresholds, List(Severity.Warning -> 5.0, Severity.Critical -> 10.0))

  test("ratio thresholds are percentages, exposed as fractions"):
    val a = Alert.Ratio.unsafeFrom(
      "x", "x", Signal.ratio(Orders)(Filter.All(), Orders.status === Status.Failed), 5.minutes,
      critical = Percent(5), warning = Some(Percent(2))
    )
    assertEquals(a.thresholds, List(Severity.Warning -> 0.02, Severity.Critical -> 0.05))

  test("percent is restricted to 0..100"):
    assertEquals(Percent(0).value, 0)
    assertEquals(Percent(100).fraction, 1.0)
    assert(compileErrors("Percent(101)").contains("between 0 and 100"))
    assert(compileErrors("Percent(-1)").contains("between 0 and 100"))
    assert(compileErrors("val p: Percent = 5").nonEmpty)
    assertEquals(Percent.from(42).map(_.value), Right(42))
    assert(Percent.from(101).isLeft)
    assert(Percent.from(-1).isLeft)

  test("ratio alerts reject raw doubles and count alerts reject percentages"):
    assert(compileErrors("""Alert.Ratio.unsafeFrom("x", "x", Signal.ratio(Orders)(Filter.All(), Filter.All()), 5.minutes, critical = 0.05)""").nonEmpty)
    assert(compileErrors("""Alert.Count.unsafeFrom("x", "x", Signal.count(Orders)(Filter.All()), 5.minutes, critical = Percent(5))""").nonEmpty)
    assertEquals(compileErrors("""Alert.Ratio.unsafeFrom("x", "x", Signal.ratio(Orders)(Filter.All(), Filter.All()), 5.minutes, critical = Percent(5))"""), "")

  test("from validates at runtime, unsafeFrom throws"):
    val sig = Signal.count(Orders)(Filter.All())
    assert(Alert.Count.from("x", "x", sig, 5.minutes, critical = 1).isRight)
    val bad = Alert.Count.from("", "x", sig, Duration.Zero, critical = Double.NaN, pendingFor = Some(-1.second))
    assertEquals(
      bad.left.map(_.split("; ").length),
      Left(4),
      bad
    )
    val ratio = Signal.ratio(Orders)(Filter.All(), Orders.status === Status.Failed)
    assert(Alert.Ratio.from("x", "x", ratio, 5.minutes, critical = Percent(5), minEvents = Some(0)).isLeft)
    intercept[IllegalArgumentException](Alert.Count.unsafeFrom("x", "x", sig, 0.seconds, critical = 1))

  test("alerts cannot bypass validation"):
    assert(compileErrors("""new Alert.Count("x", "x", Signal.count(Orders)(Filter.All()), 0.seconds, 1, None, Comparator.Above, None, Map.empty)""").nonEmpty)
    assert(compileErrors("""Alert.Count.unsafeFrom("x", "x", Signal.count(Orders)(Filter.All()), 5.minutes, critical = 1).copy(window = 0.seconds)""").nonEmpty)
    assert(compileErrors("""Signal.Count(Orders, Payments.provider === Provider.Stripe)""").nonEmpty)

  test("minEvents only exists on ratio alerts, and signals must match the alert kind"):
    assert(compileErrors("""Alert.Count.unsafeFrom("x", "x", Signal.count(Orders)(Filter.All()), 5.minutes, critical = 1, minEvents = Some(5))""").nonEmpty)
    assert(compileErrors("""Alert.Ratio.unsafeFrom("x", "x", Signal.count(Orders)(Filter.All()), 5.minutes, critical = Percent(5))""").nonEmpty)

  test("labels of another metric do not compile"):
    val errors = compileErrors("Signal.count(Orders)(Payments.provider === Provider.Stripe)")
    assert(errors.contains("Found:") || errors.contains("type mismatch"), errors)

  test("raw strings are rejected everywhere"):
    assert(compileErrors("Orders.status === \"failed\"").nonEmpty)
    assert(compileErrors("Orders.status := \"ok\"").nonEmpty)
    assert(compileErrors("Orders.status === Provider.Stripe").nonEmpty)
    assert(compileErrors("object S extends CounterDef[Long](\"s\", ValueKind.LongKind) { val user = label[String](\"user_id\") }").nonEmpty)

  test("enums without a codec cannot be used as label values"):
    assert(compileErrors("object M extends CounterDef[Long](\"m\", ValueKind.LongKind) { val r = label[Region](\"region\") }").nonEmpty)

  test("parameterised enum cases cannot derive a codec"):
    assert(compileErrors("enum Bad derives LabelCodec { case A; case B(x: Int) }").nonEmpty)
