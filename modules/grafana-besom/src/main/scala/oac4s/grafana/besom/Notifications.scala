package oac4s.grafana.besom

import besom.types.Input
import scala.concurrent.duration.*

/** One way of delivering a notification. Secrets are [[besom.types.Input]]s, so a secret stack config value (an
  * `Output`) stays encrypted in Pulumi state; plain strings work too, e.g. in tests.
  */
enum Integration:
  /** A Telegram bot posting to a chat.
    * @param botToken        the token BotFather hands out
    * @param chatId          chat, group or channel id (groups and channels are negative)
    * @param messageThreadId topic in a forum group
    * @param silent          deliver without sound
    */
  case Telegram(botToken: Input[String], chatId: String, messageThreadId: Option[String] = None, silent: Boolean = false)

/** A named set of integrations; Grafana sends each notification to all of them. */
final case class ContactPoint(name: String, integrations: List[Integration])

/** Alerts carrying all `matchers` labels (exact values) go to `contactPoint` instead of the default. */
final case class Route(matchers: Map[String, String], contactPoint: ContactPoint)

/** Grafana's notification policy tree for oac4s alerts.
  *
  * Alerts go to the first matching [[Route]], else to `default`. No-data companion rules of `ShowNoData` alerts
  * (labelled `oac4s_notify=false` by `GrafanaAlertRenderer`) are always muted: they show in Grafana, never notify.
  *
  * Grafana has one policy tree per organization, so this replaces any policies set up elsewhere.
  *
  * @param groupBy labels alerts are grouped into one notification by
  */
final case class Notifications private (
    default: ContactPoint,
    routes: List[Route],
    groupBy: List[String],
    groupWait: FiniteDuration,
    groupInterval: FiniteDuration,
    repeatInterval: FiniteDuration
):
  /** Every contact point, each once, `default` first. */
  def contactPoints: List[ContactPoint] = (default :: routes.map(_.contactPoint)).distinctBy(_.name)

object Notifications:
  def from(
      default: ContactPoint,
      routes: List[Route] = Nil,
      groupBy: List[String] = List("alertname", "alert_id"),
      groupWait: FiniteDuration = 30.seconds,
      groupInterval: FiniteDuration = 5.minutes,
      repeatInterval: FiniteDuration = 4.hours
  ): Either[String, Notifications] =
    val points = default :: routes.map(_.contactPoint)
    val problems =
      points.groupBy(_.name).collect { case (n, ps) if ps.distinct.size > 1 => s"different contact points named '$n'" }.toList.sorted ++
        points.distinct.flatMap(contactPoint) ++
        routes.collect { case r if r.matchers.isEmpty => s"route to '${r.contactPoint.name}' without matchers" } ++
        List("groupWait" -> groupWait, "groupInterval" -> groupInterval, "repeatInterval" -> repeatInterval).collect {
          case (what, d) if d < 1.second || d.toMillis % 1000 != 0 => s"$what must be whole seconds, got $d"
        }
    Either.cond(
      problems.isEmpty,
      new Notifications(default, routes, groupBy, groupWait, groupInterval, repeatInterval),
      problems.mkString("; ")
    )

  /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
  def unsafeFrom(
      default: ContactPoint,
      routes: List[Route] = Nil,
      groupBy: List[String] = List("alertname", "alert_id"),
      groupWait: FiniteDuration = 30.seconds,
      groupInterval: FiniteDuration = 5.minutes,
      repeatInterval: FiniteDuration = 4.hours
  ): Notifications =
    from(default, routes, groupBy, groupWait, groupInterval, repeatInterval).fold(e => throw IllegalArgumentException(e), identity)

  private def contactPoint(cp: ContactPoint): List[String] =
    Option.when(cp.name.isBlank)("contact point without a name").toList ++
      Option.when(cp.integrations.isEmpty)(s"contact point '${cp.name}' without integrations").toList ++
      cp.integrations.collect { case t: Integration.Telegram if t.chatId.isBlank => s"telegram in '${cp.name}' without a chat id" }
