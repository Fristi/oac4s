package usercode

import oac4s.{CounterDef, LabelCodec, LabelValue, ValueKind}
import oac4s.alerts.*
import oac4s.filter.*

enum Color derives LabelCodec:
  case Red, Green

object Paint extends CounterDef[Long]("paint", ValueKind.LongKind):
  val color = label[Color]("color")

/** Compiled from outside the `oac4s` package, as application code would be: no way to forge free-form values. */
class EncapsulationSuite extends munit.FunSuite:
  test("label values cannot be constructed from raw strings"):
    assert(compileErrors("new LabelValue[Paint.type](\"color\", \"#ff00ff\")").nonEmpty)
    assert(compileErrors("Filter.Eq[Paint.type](new LabelValue(\"color\", \"x\"))").nonEmpty)

  test("labels and codecs cannot be hand-made"):
    assert(compileErrors("new oac4s.Label[Paint.type, String](\"user_id\")").nonEmpty)
    assert(compileErrors("new LabelCodec[String] { def values = Nil; def encode(v: String) = v }").nonEmpty)
    assert(compileErrors("LabelCodec.closed[String](Nil, identity)").nonEmpty)

  test("the legitimate route still works"):
    assertEquals(Filter.Eq(Paint.color := Color.Red).toString, "Eq(LabelValue(color,Red))")
