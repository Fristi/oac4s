package oac4s.grafana.provisioner

import com.grafana.relocated.jackson.databind.JsonNode
import java.net.{URI, URLEncoder}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.util.Base64

enum GrafanaAuth:
  /** Service account token: the production option. */
  case Token(token: String)
  case Basic(user: String, password: String)

  def header: String = this match
    case Token(t)    => s"Bearer $t"
    case Basic(u, p) => "Basic " + Base64.getEncoder.encodeToString(s"$u:$p".getBytes(StandardCharsets.UTF_8))

final class GrafanaApiException(val status: Int, msg: String) extends RuntimeException(msg)

/** The slice of Grafana's HTTP API the provisioner needs: folders, dashboards and alert rule groups. */
final class GrafanaClient(baseUrl: String, auth: GrafanaAuth, http: HttpClient = HttpClient.newHttpClient()):
  private val base = baseUrl.stripSuffix("/")

  def folder(uid: String): Option[JsonNode] = getOpt(s"/api/folders/${enc(uid)}")
  def createFolder(f: Folder): Unit =
    send("POST", "/api/folders", Some(Json.compact(Json.obj("uid" -> f.uid, "title" -> f.title))))
  def updateFolder(f: Folder): Unit =
    val body = Json.obj("title" -> f.title)
    body.put("overwrite", true)
    send("PUT", s"/api/folders/${enc(f.uid)}", Some(Json.compact(body)))

  /** `{dashboard, meta}` for a dashboard uid. */
  def dashboard(uid: String): Option[JsonNode] = getOpt(s"/api/dashboards/uid/${enc(uid)}")
  def upsertDashboard(folderUid: String, dashboard: JsonNode): Unit =
    val body = Json.mapper.createObjectNode()
    body.set("dashboard", dashboard)
    body.put("folderUid", folderUid)
    body.put("overwrite", true)
    body.put("message", "oac4s provisioner")
    send("POST", "/api/dashboards/db", Some(Json.compact(body)))
  def deleteDashboard(uid: String): Unit = send("DELETE", s"/api/dashboards/uid/${enc(uid)}", None)
  /** `(uid, folderUid)` of dashboards carrying `tag`. */
  def dashboardsTagged(tag: String): List[(String, String)] =
    Json.elements(Json.parse(send("GET", s"/api/search?type=dash-db&tag=${enc(tag)}", None)))
      .map(n => n.path("uid").asText -> n.path("folderUid").asText)

  def ruleGroup(folderUid: String, group: String): Option[JsonNode] = getOpt(groupPath(folderUid, group))
  /** Replaces the whole group. Without `disableProvenance` the rules are locked against UI edits. */
  def putRuleGroup(folderUid: String, group: String, json: String, disableProvenance: Boolean): Unit =
    send("PUT", groupPath(folderUid, group), Some(json), if disableProvenance then List("X-Disable-Provenance" -> "true") else Nil)
  def deleteRuleGroup(folderUid: String, group: String): Unit = send("DELETE", groupPath(folderUid, group), None)
  /** `(folderUid, group)` of every alert rule group. */
  def ruleGroups: Set[(String, String)] =
    Json.elements(Json.parse(send("GET", "/api/v1/provisioning/alert-rules", None)))
      .map(r => r.path("folderUID").asText -> r.path("ruleGroup").asText).toSet

  private def groupPath(folderUid: String, group: String) =
    s"/api/v1/provisioning/folder/${enc(folderUid)}/rule-groups/${enc(group)}"

  private def enc(s: String): String = URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20")

  private def getOpt(path: String): Option[JsonNode] =
    try Some(Json.parse(send("GET", path, None)))
    catch case e: GrafanaApiException if e.status == 404 => None

  private def send(method: String, path: String, body: Option[String], headers: List[(String, String)] = Nil): String =
    val req = HttpRequest.newBuilder(URI.create(base + path))
      .header("Authorization", auth.header)
      .header("Accept", "application/json")
      .method(method, body.fold(HttpRequest.BodyPublishers.noBody())(HttpRequest.BodyPublishers.ofString))
    if body.isDefined then req.header("Content-Type", "application/json")
    headers.foreach((k, v) => req.header(k, v))
    val res = http.send(req.build(), HttpResponse.BodyHandlers.ofString())
    if res.statusCode / 100 != 2 then
      throw GrafanaApiException(res.statusCode, s"$method $path: HTTP ${res.statusCode}: ${res.body}")
    res.body
