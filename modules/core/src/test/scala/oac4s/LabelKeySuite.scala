package oac4s

enum Tenant derives LabelCodec:
  case Acme, Globex

val TenantKey = LabelKey[Tenant]("tenant")

object Requests extends CounterDef[Long]("requests", ValueKind.LongKind):
  val tenant = label(TenantKey)

object Other extends CounterDef[Long]("other", ValueKind.LongKind):
  val tenant = label(TenantKey)

class LabelKeySuite extends munit.FunSuite:
  test("labels from a shared key are ordinary labels that remember their key"):
    assertEquals(Requests.labels.map(_.key), List("tenant"))
    assertEquals(Requests.tenant.shared, Some(TenantKey))
    assertEquals(Requests.maxSeries, Some(BigInt(3)))
    assertEquals((Requests.tenant := Tenant.Acme).toPair, "tenant" -> "Acme")

  test("a shared key clashing with a declared label is rejected"):
    object Clash extends CounterDef[Long]("clash", ValueKind.LongKind):
      val a = label[Tenant]("tenant")
      val b = label(TenantKey)
    assertEquals(Clash.validate, Left("clash: duplicate label 'tenant'"))
    assertEquals(Clash.labels.map(_.key), List("tenant"))
    assertEquals(Requests.validate, Right(()))

    val alg = new CounterAlgebra[Option]:
      type Counter[M, A]   = Unit
      type CounterValue[A] = Unit
      protected def CounterValues: Primitives[CounterValue] = null
      protected def createCounter[A](definition: CounterDef[A]): Option[Unit] = Some(())
      protected def addValue[M, A](counter: Unit, value: A, labels: LabelValue[M]*): Option[Unit] = Some(())
    assertEquals(alg.counter(Clash), Left("clash: duplicate label 'tenant'"))
    intercept[IllegalArgumentException](alg.unsafeCounter(Clash))
    assertEquals(alg.counter(Requests), Right(Some(())))

  test("labels from a shared key stay scoped to their metric"):
    val prefix = "def f(alg: CounterAlgebra[Option])(c: alg.Counter[Requests.type, Long]) = "
    assertEquals(compileErrors(prefix + "alg.add(c, 1L, Requests.tenant := Tenant.Acme)"), "")
    assert(compileErrors(prefix + "alg.add(c, 1L, Other.tenant := Tenant.Acme)").nonEmpty)
