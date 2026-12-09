package oac4s.grafana.besom

import scala.concurrent.duration.*

class NotificationsSuite extends munit.FunSuite:
  private def telegram(chatId: String = "-100123") = Integration.Telegram(botToken = "token", chatId = chatId)
  private val ops     = ContactPoint("ops", List(telegram()))
  private val oncall  = ContactPoint("oncall", List(telegram("-100456")))

  test("default and routes"):
    val n = Notifications.unsafeFrom(ops, List(Route(Map("severity" -> "critical"), oncall), Route(Map("alert_id" -> "x"), ops)))
    assertEquals(n.contactPoints.map(_.name), List("ops", "oncall"))

  test("contact points need a name, integrations and a telegram chat id"):
    assertEquals(
      Notifications.from(ContactPoint("", List(telegram("")))),
      Left("contact point without a name; telegram in '' without a chat id")
    )
    assertEquals(Notifications.from(ContactPoint("ops", Nil)), Left("contact point 'ops' without integrations"))

  test("one name, one contact point"):
    val other = ContactPoint("ops", List(telegram("-1")))
    assertEquals(Notifications.from(ops, List(Route(Map("a" -> "b"), other))), Left("different contact points named 'ops'"))

  test("routes need matchers"):
    assertEquals(Notifications.from(ops, List(Route(Map.empty, oncall))), Left("route to 'oncall' without matchers"))

  test("timings are whole seconds"):
    assertEquals(Notifications.from(ops, groupWait = 1500.millis), Left("groupWait must be whole seconds, got 1500 milliseconds"))
