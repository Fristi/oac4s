package oac4s

final case class Bytes(n: Long)
final case class Kib(n: Int)

object ToDouble extends Primitives[[A] =>> A => Double]:
  def long: Long => Double                                       = _.toDouble
  def double: Double => Double                                   = identity
  def contramap[A, B](fa: A => Double)(f: B => A): B => Double = f.andThen(fa)

class ValueKindSuite extends munit.FunSuite:
  private val BytesKind = ValueKind.LongKind.contramap[Bytes](_.n).withUnit("By")

  test("primitives carry no unit"):
    assertEquals(ValueKind.LongKind.unit, None)
    assertEquals(ValueKind.DoubleKind.unit, None)

  test("contramap converts before handing values to the backend"):
    assertEquals(BytesKind.select(ToDouble)(Bytes(42)), 42.0)
    assertEquals(BytesKind.unit, Some("By"))

  test("nested contramaps apply the outermost function first and keep the unit"):
    val kib = BytesKind.contramap[Kib](k => Bytes(k.n * 1024L))
    assertEquals(kib.select(ToDouble)(Kib(2)), 2048.0)
    assertEquals(kib.unit, Some("By"))

  test("withUnit replaces the unit, also on primitives"):
    assertEquals(BytesKind.withUnit("KiBy").unit, Some("KiBy"))
    val ms = ValueKind.DoubleKind.withUnit("ms")
    assertEquals(ms.unit, Some("ms"))
    assertEquals(ms.select(ToDouble)(1.5), 1.5)

  test("effectiveUnit prefers the definition's explicit unit over the kind's"):
    object FromKind extends CounterDef[Bytes]("a", BytesKind)
    object Explicit extends CounterDef[Bytes]("b", BytesKind, unit = Some("KiBy"))
    object NoUnit   extends CounterDef[Long]("c", ValueKind.LongKind)
    assertEquals(FromKind.effectiveUnit, Some("By"))
    assertEquals(Explicit.effectiveUnit, Some("KiBy"))
    assertEquals(NoUnit.effectiveUnit, None)
