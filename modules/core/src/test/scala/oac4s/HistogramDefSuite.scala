package oac4s

final case class Millis(n: Long)
val SecondsKind: ValueKind[Millis] = ValueKind.DoubleKind.contramap[Millis](_.n / 1000.0).withUnit("s")

object Latency extends HistogramDef[Millis]("latency", Buckets.unsafeFrom(SecondsKind)(Millis(50), Millis(250), Millis(1000))):
  val tenant = label(TenantKey)

class HistogramDefSuite extends munit.FunSuite:
  test("boundaries are converted with the kind"):
    assertEquals(Latency.bounds, Vector(0.05, 0.25, 1.0))
    assertEquals(Latency.effectiveUnit, Some("s"))

  test("maxSeries counts one series per bucket plus +Inf, _sum and _count"):
    assertEquals(Latency.maxLabelSets, Some(BigInt(3)))
    assertEquals(Latency.maxSeries, Some(BigInt(3 * 6)))

  test("invalid boundaries are rejected"):
    def check(bounds: List[Double], msg: String) =
      val e = Buckets.from(ValueKind.DoubleKind)(bounds*)
      assert(e.left.exists(_.contains(msg)), e)
    check(Nil, "at least one")
    check(List(1.0, Double.PositiveInfinity), "finite")
    check(List(1.0, 1.0), "strictly increasing")
    check(List(2.0, 1.0), "strictly increasing")
    intercept[IllegalArgumentException](Buckets.unsafeFrom(ValueKind.DoubleKind)())

  test("histograms only accept labels of their own definition"):
    val prefix = "def f(alg: HistogramAlgebra[Option])(h: alg.Histogram[Latency.type, Millis]) = "
    assertEquals(compileErrors(prefix + "alg.record(h, Millis(5), Latency.tenant := Tenant.Acme)"), "")
    assert(compileErrors(prefix + "alg.record(h, Millis(5), Requests.tenant := Tenant.Acme)").nonEmpty)
    assert(compileErrors(prefix + "alg.record(h, 5L, Latency.tenant := Tenant.Acme)").nonEmpty)
