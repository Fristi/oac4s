package oac4s.grafana.provisioner

import com.grafana.relocated.jackson.databind.{JsonNode, ObjectMapper, SerializationFeature}
import com.grafana.relocated.jackson.databind.node.{ArrayNode, ObjectNode}
import scala.jdk.CollectionConverters.*

/** JSON helpers on the Jackson copy relocated into the Grafana Foundation SDK, so the provisioner adds no deps. */
private[provisioner] object Json:
  val mapper: ObjectMapper = ObjectMapper()
  private val pretty       = mapper.copy().enable(SerializationFeature.INDENT_OUTPUT)

  def parse(s: String): JsonNode       = mapper.readTree(s)
  def compact(n: JsonNode): String     = mapper.writeValueAsString(n)
  def prettyPrint(n: JsonNode): String = pretty.writeValueAsString(n) + "\n"

  def obj(fields: (String, String)*): ObjectNode =
    val o = mapper.createObjectNode()
    fields.foreach((k, v) => o.put(k, v))
    o

  def text(n: JsonNode, field: String): Option[String] =
    Option(n.get(field)).filter(_.isTextual).map(_.asText)

  def elements(n: JsonNode): List[JsonNode] = if n == null then Nil else n.elements.asScala.toList

  /** Keys whose value must match exactly: removing an entry from them is a change. */
  private val ExactKeys = Set("labels", "annotations", "tags")

  /** Whether `actual` (as stored by Grafana) is what `desired` asked for. Grafana adds fields on save (`id`,
    * `version`, `updated`, query defaults, ...), so object keys only present in `actual` are ignored, except below
    * [[ExactKeys]]. `null` in `desired` means unset (the SDK writes unset fields as `null`) and matches anything.
    * Arrays must have the same length and match element-wise; numbers compare by value.
    */
  def matches(desired: JsonNode, actual: JsonNode): Boolean = matches(desired, actual, exact = false)

  private def matches(d: JsonNode, a: JsonNode, exact: Boolean): Boolean =
    if d.isNull then true
    else if a == null || a.isMissingNode || a.isNull then false
    else if d.isObject then
      a.isObject &&
      (!exact || a.size == d.properties.asScala.count(!_.getValue.isNull)) &&
      d.properties.asScala.forall(e => matches(e.getValue, a.get(e.getKey), exact || ExactKeys(e.getKey)))
    else if d.isArray then
      a.isArray && a.size == d.size && (0 until d.size).forall(i => matches(d.get(i), a.get(i), exact))
    else if d.isNumber then a.isNumber && d.decimalValue.compareTo(a.decimalValue) == 0
    else d == a

  /** `dashboard` with `tag` added to its `tags`. */
  def withTag(dashboard: JsonNode, tag: String): JsonNode =
    val d    = dashboard.deepCopy[JsonNode]().asInstanceOf[ObjectNode]
    val tags = Option(d.get("tags")).collect { case a: ArrayNode => a }.getOrElse(d.putArray("tags"))
    if !tags.elements.asScala.exists(_.asText == tag) then tags.add(tag)
    d

  /** Rule group `group` without the per-rule fields Grafana assigns (`id`, `orgID`, `updated`, `provenance`). */
  def withoutServerRuleFields(group: JsonNode): JsonNode =
    val g = group.deepCopy[JsonNode]()
    elements(g.get("rules")).foreach {
      case r: ObjectNode => r.remove(java.util.List.of("id", "orgID", "updated", "provenance"))
      case _             => ()
    }
    g
