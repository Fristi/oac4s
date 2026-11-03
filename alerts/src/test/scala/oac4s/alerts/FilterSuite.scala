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
    import Orders.*
    val f = status === Status.Failed && channel =!= Channel.Web && Filter.All()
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
    val a = Alert("x", "x", Signal.count(Orders)(Orders.status === Status.Failed), 5.minutes, critical = 10, warning = Some(5))
    assertEquals(a.thresholds, List(Severity.Warning -> 5.0, Severity.Critical -> 10.0))

  test("ratio thresholds are percentages, exposed as fractions"):
    val a = Alert(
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
    assert(compileErrors("""Alert("x", "x", Signal.ratio(Orders)(Filter.All(), Filter.All()), 5.minutes, critical = 0.05)""").nonEmpty)
    assert(compileErrors("""Alert("x", "x", Signal.count(Orders)(Filter.All()), 5.minutes, critical = Percent(5))""").nonEmpty)
    assertEquals(compileErrors("""Alert("x", "x", Signal.ratio(Orders)(Filter.All(), Filter.All()), 5.minutes, critical = Percent(5))"""), "")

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
