package oac4s.filter

import oac4s.{CounterDef, LabelCodec, StringValued, ValueKind}

enum Status(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok     extends Status("ok")
  case Failed extends Status("failed")

enum Channel derives LabelCodec:
  case Web, Mobile, Api

object Orders extends CounterDef[Long]("orders", ValueKind.LongKind):
  val status  = label[Status]("status")
  val channel = label[Channel]("channel")

object Other extends CounterDef[Long]("other", ValueKind.LongKind):
  val channel = label[Channel]("channel")

class FilterAstSuite extends munit.FunSuite:
  test("filters flatten to atoms with encoded values"):
    val f = Orders.status === Status.Failed && Orders.channel =!= Channel.Web && Filter.All()
    assertEquals(f.atoms.map(_.toString), List("Eq(LabelValue(status,failed))", "NotEq(LabelValue(channel,Web))"))

  test("All is the identity of &&"):
    val f = Orders.status === Status.Ok
    assertEquals(Filter.All[Orders.type]() && f, f)
    assertEquals(f && Filter.All(), f)
    assertEquals(Filter.All[Orders.type]().atoms, Nil)

  test("in keeps values in order"):
    assertEquals(
      Orders.channel.in(Channel.Api, Channel.Web),
      Filter.In("channel", List(Orders.channel := Channel.Api, Orders.channel := Channel.Web))
    )

  test("filters on labels of different metrics cannot be combined"):
    assert(compileErrors("Orders.status === Status.Ok && Other.channel === Channel.Web").nonEmpty)
