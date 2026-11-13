package usercode

import _root_.coulomb.*
import _root_.coulomb.syntax.*
import _root_.coulomb.units.info.Byte
import _root_.coulomb.units.si.prefixes.Kilo
import cats.effect.IO
import oac4s.CounterDef
import oac4s.coulomb.CoulombKinds
import oac4s.otel4s.Otel4sCounterAlgebra

object Sent extends CounterDef[Quantity[Long, Byte]]("net.sent", CoulombKinds.long[Byte]("By"))

class CoulombImportSuite extends munit.FunSuite:
  private inline val sig = "(alg: Otel4sCounterAlgebra[IO], c: alg.Counter[Sent.type, Quantity[Long, Byte]]) => "

  test("the exact unit works without an import"):
    assertNoDiff(compileErrors(sig + "alg.add(c, 2L.withUnit[Byte])"), "")

  test("other units need `import oac4s.coulomb.given`, and the error says so"):
    assert(compileErrors(sig + "alg.add(c, 2L.withUnit[Kilo * Byte])").contains("import oac4s.coulomb.given"))
    assertNoDiff(compileErrors("import oac4s.coulomb.given\n" + sig + "alg.add(c, 2L.withUnit[Kilo * Byte])"), "")

  test("whole-factor Long conversions are exact"):
    import oac4s.coulomb.given
    val big = (1L << 60) + 1
    assertEquals(summon[oac4s.Accepts[Quantity[Long, Byte], Quantity[Long, Byte]]](big.withUnit[Byte]).value, big)
    assertEquals(summon[oac4s.Accepts[Quantity[Long, Byte], Quantity[Long, Kilo * Byte]]](3L.withUnit[Kilo * Byte]).value, 3000L)
