package oac4s.semconv

import org.snakeyaml.engine.v2.api.{Load, LoadSettings}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/** Reads semantic convention YAML (the `groups:` format of the semantic-conventions repo's `model/` directory).
  * Attributes are defined in `attribute_group`s (`id:`) and used by reference (`ref:`) from metrics and other
  * groups; `extends` pulls in the attributes of another group. Metrics are the groups of `type: metric`.
  */
object SemconvParser:
  private type Y = Map[String, Any]

  /** Every metric defined in `files`, with references resolved across all of them, in file order. */
  def parse(files: List[Path]): Either[String, List[Metric]] =
    for
      docs   <- traverse(files)(f => load(Files.readString(f, StandardCharsets.UTF_8)).left.map(e => s"$f: $e"))
      metrics <- parseGroups(docs.flatten)
    yield metrics

  /** Like [[parse]], for YAML documents given as strings. */
  def parseStrings(yamls: List[String]): Either[String, List[Metric]] =
    traverse(yamls)(load).flatMap(ds => parseGroups(ds.flatten))

  private def load(yaml: String): Either[String, List[Y]] =
    try
      val root = Load(LoadSettings.builder().build()).loadFromString(yaml)
      toScala(root) match
        case m: Map[?, ?] =>
          m.asInstanceOf[Y].get("groups") match
            case Some(gs: List[?]) => traverse(gs)(asMap(_, "group"))
            case None              => Right(Nil)
            case Some(other)       => Left(s"'groups' must be a list, got $other")
        case null  => Right(Nil)
        case other => Left(s"expected a mapping with 'groups', got $other")
    catch case e: Exception => Left(s"invalid YAML: ${e.getMessage}")

  private def parseGroups(groups: List[Y]): Either[String, List[Metric]] =
    val byId = groups.flatMap(g => str(g, "id").map(_ -> g)).toMap
    for
      defs    <- traverse(groups.flatMap(g => list(g, "attributes")))(asMap(_, "attribute"))
                   .flatMap(as => traverse(as.filter(_.contains("id")))(attribute))
      registry = defs.map(a => a.id -> a).toMap
      metrics <- traverse(groups.filter(g => str(g, "type").contains("metric")))(metric(_, byId, registry))
    yield metrics

  private def metric(g: Y, groups: Map[String, Y], registry: Map[String, Attribute]): Either[String, Metric] =
    val id = str(g, "id").getOrElse("<no id>")
    val result =
      for
        name       <- str(g, "metric_name").toRight("missing 'metric_name'")
        instrument <- str(g, "instrument").toRight("missing 'instrument'").flatMap(Instrument.from)
        valueType  <- valueType(g)
        attributes <- groupAttributes(g, groups, registry, Set(id))
      yield Metric(
        id = id,
        name = name,
        instrument = instrument,
        unit = str(g, "unit").filter(_.nonEmpty),
        valueType = valueType,
        brief = str(g, "brief").map(_.trim),
        note = str(g, "note").map(_.trim),
        stability = str(g, "stability"),
        deprecated = g.contains("deprecated"),
        attributes = attributes
      )
    result.left.map(e => s"metric '$id': $e")

  /** Attributes of `extends` first, then the group's own; a later use of the same attribute replaces an earlier one. */
  private def groupAttributes(
      g: Y,
      groups: Map[String, Y],
      registry: Map[String, Attribute],
      seen: Set[String]
  ): Either[String, List[MetricAttribute]] =
    val inherited = str(g, "extends") match
      case None                       => Right(Nil)
      case Some(p) if seen.contains(p) => Left(s"cyclic 'extends' through '$p'")
      case Some(p) =>
        groups.get(p).toRight(s"extends unknown group '$p'").flatMap(groupAttributes(_, groups, registry, seen + p))
    for
      parent <- inherited
      own    <- traverse(list(g, "attributes"))(a => asMap(a, "attribute").flatMap(use(_, registry)))
    yield
      val ownIds = own.map(_.attribute.id).toSet
      parent.filterNot(a => ownIds(a.attribute.id)) ++ own

  private def use(a: Y, registry: Map[String, Attribute]): Either[String, MetricAttribute] =
    val base = str(a, "ref") match
      case Some(ref) => registry.get(ref).toRight(s"unknown attribute ref '$ref'")
      case None      => attribute(a)
    base.map(attr => MetricAttribute(attr, requirementLevel(a.get("requirement_level")), str(a, "brief").map(_.trim).orElse(attr.brief)))

  private def attribute(a: Y): Either[String, Attribute] =
    for
      id  <- str(a, "id").toRight("attribute without 'id' or 'ref'")
      tpe <- attributeType(a.get("type")).left.map(e => s"attribute '$id': $e")
    yield Attribute(id, tpe, str(a, "brief").map(_.trim), str(a, "stability"))

  private def attributeType(t: Option[Any]): Either[String, AttributeType] = t match
    case Some("string")  => Right(AttributeType.Str)
    case Some("boolean") => Right(AttributeType.Bool)
    case Some(s: String) => Right(AttributeType.Unsupported(s))
    case Some(m: Map[?, ?]) =>
      val members = m.asInstanceOf[Y].get("members") match
        case Some(ms: List[?]) => traverse(ms)(asMap(_, "member")).flatMap(traverse(_)(member))
        case _                 => Left("enum type without 'members'")
      members.map(AttributeType.Enum(_))
    case other => Left(s"unsupported type $other")

  private def member(m: Y): Either[String, Member] =
    for
      id    <- str(m, "id").toRight("enum member without 'id'")
      value <- m.get("value").map(_.toString).toRight(s"enum member '$id' without 'value'")
    yield Member(id, value, str(m, "brief").map(_.trim), m.contains("deprecated"))

  private def valueType(g: Y): Either[String, Option[ValueType]] =
    val annotated = for
      as <- g.get("annotations").collect { case m: Map[?, ?] => m.asInstanceOf[Y] }
      cg <- as.get("code_generation").collect { case m: Map[?, ?] => m.asInstanceOf[Y] }
      vt <- str(cg, "metric_value_type")
    yield vt
    annotated match
      case None           => Right(None)
      case Some("int")    => Right(Some(ValueType.Int))
      case Some("double") => Right(Some(ValueType.Double))
      case Some(other)    => Left(s"unsupported metric_value_type '$other'")

  /** `recommended`, or a single-key mapping such as `conditionally_required: <condition>`. Defaults to `recommended`. */
  private def requirementLevel(r: Option[Any]): String = r match
    case Some(s: String)    => s
    case Some(m: Map[?, ?]) => m.keys.headOption.map(_.toString).getOrElse("recommended")
    case _                  => "recommended"

  private def str(m: Y, k: String): Option[String] = m.get(k).collect {
    case s: String => s
    case n: (Int | Long | Double | Boolean) => n.toString
  }

  private def list(m: Y, k: String): List[Any] = m.get(k) match
    case Some(l: List[?]) => l
    case _                => Nil

  private def asMap(a: Any, what: String): Either[String, Y] = a match
    case m: Map[?, ?] => Right(m.asInstanceOf[Y])
    case other        => Left(s"$what must be a mapping, got $other")

  private def toScala(a: Any): Any = a match
    case m: java.util.Map[?, ?] => m.asScala.toList.map((k, v) => k.toString -> toScala(v)).toMap
    case l: java.util.List[?]   => l.asScala.toList.map(toScala)
    case other                  => other

  private def traverse[A, B](as: List[A])(f: A => Either[String, B]): Either[String, List[B]] =
    as.foldRight(Right(Nil): Either[String, List[B]])((a, acc) => for b <- f(a); bs <- acc yield b :: bs)
