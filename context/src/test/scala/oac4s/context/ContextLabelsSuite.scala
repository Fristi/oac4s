package oac4s.context

import oac4s.{CounterDef, LabelCodec, LabelKey, ValueKind}

enum Tenant derives LabelCodec:
  case Acme, Globex

enum Route derives LabelCodec:
  case Home, Checkout

val TenantKey = LabelKey[Tenant]("tenant")
val RouteKey  = LabelKey[Route]("route")

object Requests extends CounterDef[Long]("requests", ValueKind.LongKind):
  val route  = label[Route]("route")  // a plain label, not declared from RouteKey
  val tenant = label(TenantKey)

class ContextLabelsSuite extends munit.FunSuite:
  test("labelsFor picks shared keys the metric declared, omitting absent ones"):
    assertEquals(ContextLabels.empty.labelsFor(Requests), Nil)
    // RouteKey has the same name as Requests.route, but Requests did not declare it from RouteKey.
    val ctx = ContextLabels.empty ++ (TenantKey := Tenant.Acme, RouteKey := Route.Checkout)
    assertEquals(ctx.labelsFor(Requests).map(_.toPair), List("tenant" -> "Acme"))

  test("inner values win"):
    val ctx = ContextLabels.empty ++ (TenantKey := Tenant.Acme) ++ (TenantKey := Tenant.Globex)
    assertEquals(ctx.toMap, Map("tenant" -> "Globex"))

  test("decorated counters only accept labels of their own definition"):
    val prefix = "(alg: ContextualCounterAlgebra[Option, [M, A] =>> Unit], c: ContextualCounter[Requests.type, Long, Unit]) => "
    assertEquals(compileErrors(prefix + "alg.add(c, 1L, Requests.tenant := Tenant.Acme)"), "")
    assert(compileErrors(prefix + "alg.add(c, 1L, \"tenant\" -> \"x\")").nonEmpty)
