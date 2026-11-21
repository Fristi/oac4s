package oac4s.semconv

/** The parts of an OpenTelemetry semantic convention model that oac4s metric definitions are generated from. */
enum Instrument:
  case Counter, Gauge, UpDownCounter, Histogram

object Instrument:
  def from(s: String): Either[String, Instrument] = s match
    case "counter"       => Right(Counter)
    case "gauge"         => Right(Gauge)
    case "updowncounter" => Right(UpDownCounter)
    case "histogram"     => Right(Histogram)
    case other           => Left(s"unsupported instrument '$other'")

enum ValueType:
  case Int, Double

/** A member of an enum attribute: `id` names the case, `value` is what is recorded. */
final case class Member(id: String, value: String, brief: Option[String], deprecated: Boolean)

enum AttributeType:
  case Str
  case Bool
  case Enum(members: List[Member])
  /** int, double, arrays, templates: not supported as labels. */
  case Unsupported(name: String)

final case class Attribute(id: String, tpe: AttributeType, brief: Option[String], stability: Option[String])

/** An attribute as used by a metric, with the requirement level the metric gives it (`required`, `recommended`,
  * `conditionally_required`, `opt_in`), and its description of the attribute on this metric.
  */
final case class MetricAttribute(attribute: Attribute, requirementLevel: String, brief: Option[String])

final case class Metric(
    id: String,
    name: String,
    instrument: Instrument,
    unit: Option[String],
    valueType: Option[ValueType],
    brief: Option[String],
    note: Option[String],
    stability: Option[String],
    deprecated: Boolean,
    attributes: List[MetricAttribute]
)
