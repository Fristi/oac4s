package oac4s

import scala.collection.mutable.ListBuffer
import scala.compiletime.{constValueTuple, summonAll}
import scala.deriving.Mirror

/** The numeric representation of a metric, reified as a value so pure definitions can carry it.
  *
  * Backends only understand `Long` and `Double`. A richer type is mapped onto one of them with [[contramap]], and can
  * carry its OpenTelemetry unit with [[withUnit]]:
  * {{{
  * final case class Bytes(n: Long)
  * val BytesKind: ValueKind[Bytes] = ValueKind.LongKind.contramap[Bytes](_.n).withUnit("By")
  * }}}
  * The `squants` and `coulomb` modules provide kinds for physical quantities in any unit.
  */
enum ValueKind[A]:
  case LongKind   extends ValueKind[Long]
  case DoubleKind extends ValueKind[Double]

  /** Values of `A` recorded as `B` (ultimately a primitive) after applying `f`. Build with [[contramap]]. */
  case Contramap[A, B](base: ValueKind[B], f: A => B, otelUnit: Option[String]) extends ValueKind[A]

  /** The OpenTelemetry unit (UCUM, e.g. `"By"`, `"s"`) values of this kind are expressed in, if known. Used when the
    * [[MetricDef]] doesn't set one explicitly.
    */
  final def unit: Option[String] = this match
    case c: Contramap[?, ?] => c.otelUnit
    case _                  => None

  /** Records values of `B` by converting them to `A` first. Keeps the current [[unit]]. */
  final def contramap[B](g: B => A): ValueKind[B] = this match
    case c: Contramap[A, b] @unchecked => Contramap[B, b](c.base, g.andThen(c.f), c.otelUnit)
    case primitive                     => Contramap[B, A](primitive, g, None)

  /** The same kind, expressed in `otelUnit` (a UCUM unit such as `"By"` or `"ms"`). */
  final def withUnit(otelUnit: String): ValueKind[A] = this match
    case c: Contramap[A, b] @unchecked => Contramap[A, b](c.base, c.f, Some(otelUnit))
    case primitive                     => Contramap[A, A](primitive, identity, Some(otelUnit))

  /** Bridges to the backend-specific evidence exposed through [[Primitives]]. */
  final def select[G[_]](p: Primitives[G]): G[A] = this match
    case LongKind                      => p.long
    case DoubleKind                    => p.double
    case c: Contramap[A, b] @unchecked => p.contramap(c.base.select(p))(c.f)

  /** Converts a value to the `Double` it is recorded as (after any [[contramap]]), e.g. to compare it with a
    * threshold or bucket boundary.
    */
  final def toDouble: A => Double = select(ValueKind.DoubleView)

object ValueKind:
  private[oac4s] val DoubleView: Primitives[[X] =>> X => Double] = new:
    def long: Long => Double                                     = _.toDouble
    def double: Double => Double                                 = identity
    def contramap[A, B](fa: A => Double)(f: B => A): B => Double = f.andThen(fa)

/** Mix into an enum to choose the exact string each case is emitted / matched as (default: the case name).
  * {{{
  * enum Outcome(val labelValue: String) extends StringValued derives LabelCodec:
  *   case Ok     extends Outcome("ok")
  *   case Failed extends Outcome("failed")
  * }}}
  */
trait StringValued:
  def labelValue: String

/** Encoding of a label's values. Either **closed**, from `derives LabelCodec` on an enum (or sealed hierarchy) whose
  * cases are all singletons, or **open**: any `String` (the given [[LabelCodec.string]]). Prefer closed sets: they
  * bound the metric's cardinality and let backends spell out every group. Open labels suit values only known at
  * runtime, such as JVM memory pool or GC names; their groups are the ones observed. `Boolean` is closed
  * (`"false"`, `"true"`).
  */
sealed trait LabelCodec[V]:
  /** Every value this label can take, in declaration order; `None` for an open label. */
  def values: Option[List[V]]
  def encode(value: V): String
  final def encodedValues: Option[List[String]] = values.map(_.map(encode))
  final def isOpen: Boolean                      = values.isEmpty

object LabelCodec:
  private final class Closed[V] private (vs: List[V], enc: V => String) extends LabelCodec[V]:
    def values: Option[List[V]]  = Some(vs)
    def encode(value: V): String = enc(value)

  private object Closed:
    def from[V](values: List[V], enc: V => String): Either[String, LabelCodec[V]] =
      val dupes = values.map(enc).groupBy(identity).collect { case (v, vs) if vs.size > 1 => v }
      Either.cond(
        dupes.isEmpty,
        new Closed(values, enc),
        s"label values must be unique, duplicated: ${dupes.mkString(", ")}"
      )

  private object Open extends LabelCodec[String]:
    def values: Option[List[String]]  = None
    def encode(value: String): String = value

  /** Any string, recorded as is. Unbounded: keep the values low-cardinality. */
  given string: LabelCodec[String] = Open

  /** `false` and `true`, encoded as `"false"` and `"true"`. */
  given boolean: LabelCodec[Boolean] = closed(List(false, true), _.toString)

  /** Not public API: only reachable through [[derived]]. Public-in-bytecode so the inline expansion can call it.
    * Throws `IllegalArgumentException` on duplicate encoded values, since a `derives` clause has no way to report
    * an error value.
    */
  @scala.annotation.publicInBinary
  private[oac4s] def closed[V](values: List[V], enc: V => String): LabelCodec[V] =
    Closed.from(values, enc).fold(e => throw IllegalArgumentException(e), identity)

  /** Encodes each case by its [[StringValued.labelValue]] if defined, otherwise by its name. Fails to compile if
    * any case has parameters (that would allow unbounded values).
    */
  inline def derived[V](using m: Mirror.SumOf[V]): LabelCodec[V] =
    val values = summonAll[Tuple.Map[m.MirroredElemTypes, ValueOf]].toList
      .map(_.asInstanceOf[ValueOf[V]].value)
    val names = constValueTuple[m.MirroredElemLabels].toList.map(_.toString).toVector
    closed(values, {
      case s: StringValued => s.labelValue
      case v               => names(m.ordinal(v))
    })

/** A label dimension shared by several metrics, e.g. the tenant a request is handled for. Metrics declare a label of
  * it with [[MetricDef.label]]; the result is an ordinary, metric-scoped [[Label]]. Other modules (e.g. `context`)
  * can recognise labels by the shared key they were declared from. Keys are compared by identity.
  * {{{
  * val TenantKey = LabelKey[Tenant]("tenant")
  * object Requests extends CounterDef[Long]("requests", ValueKind.LongKind):
  *   val tenant = label(TenantKey)
  * }}}
  */
final class LabelKey[V](val key: String)(using val codec: LabelCodec[V]):
  override def toString: String = s"LabelKey($key)"

/** A label (attribute key) owned by metric `M` whose values have type `V`. `M` is a phantom type, the singleton type
  * of the owning [[MetricDef]], so labels of one metric cannot be used with another. Only created via
  * [[MetricDef.label]].
  */
final class Label[M, V] private[oac4s] (val key: String, val shared: Option[LabelKey[V]])(using val codec: LabelCodec[V]):
  def :=(value: V): LabelValue[M] = new LabelValue(key, codec.encode(value))
  override def toString: String  = s"Label($key)"

/** A label key with an encoded value drawn from the label's closed value set. Only created via [[Label.:=]].
  * (Not a case class: that would expose a public `apply`/`copy` to forge arbitrary values.)
  */
final class LabelValue[M] private[oac4s] (val key: String, val value: String):
  def toPair: (String, String) = key -> value
  override def equals(other: Any): Boolean = other match
    case lv: LabelValue[?] => lv.key == key && lv.value == value
    case _                 => false
  override def hashCode: Int     = (key, value).##
  override def toString: String  = s"LabelValue($key,$value)"

/** A pure, backend-independent description of a metric: its name, value kind, unit and closed-set labels. The same
  * definition is used to create the runtime instrument and to declare alerts on it. See [[CounterDef]],
  * [[HistogramDef]], [[GaugeDef]] and [[UpDownCounterDef]].
  */
sealed abstract class MetricDef[A](
    val name: String,
    val kind: ValueKind[A],
    val description: Option[String] = None,
    val unit: Option[String] = None
):
  private val registered = ListBuffer.empty[Label[this.type, ?]]
  private val duplicates = ListBuffer.empty[String]

  /** Declares a label whose values come from the closed set `V` (an enum deriving [[LabelCodec]]). */
  protected final def label[V](key: String)(using LabelCodec[V]): Label[this.type, V] =
    register(new Label[this.type, V](key, None))

  /** Declares this metric's label for the shared dimension `key`. */
  protected final def label[V](key: LabelKey[V]): Label[this.type, V] =
    register(new Label[this.type, V](key.key, Some(key))(using key.codec))

  // Labels are `val`s in the metric's body, which can't return an error: duplicates are reported by `validate`.
  private def register[V](l: Label[this.type, V]): Label[this.type, V] =
    if registered.exists(_.key == l.key) then duplicates += l.key else registered += l
    l

  /** `Left` if a label key is declared more than once. The algebras check this before creating an instrument. */
  final def validate: Either[String, Unit] =
    Either.cond(duplicates.isEmpty, (), s"$name: duplicate label ${duplicates.distinct.map(k => s"'$k'").mkString(", ")}")

  /** Labels declared on this metric, in declaration order. */
  final def labels: List[Label[this.type, ?]] = registered.toList

  /** Upper bound on the number of label sets this metric can produce: each label is either absent or one of its
    * values. `None` (unbounded) if a label is open.
    */
  final def maxLabelSets: Option[BigInt] =
    labels.foldLeft(Option(BigInt(1)))((acc, l) => acc.zip(l.codec.values).map((n, vs) => n * (vs.size + 1)))

  /** Upper bound on the number of time series this metric can produce. `None` (unbounded) if a label is open. */
  def maxSeries: Option[BigInt] = maxLabelSets

  /** The unit the metric is exported with: the explicit [[unit]] if set, otherwise the one carried by [[kind]]. */
  final def effectiveUnit: Option[String] = unit.orElse(kind.unit)

/** A metric whose data are events: counter increments or histogram observations. Signals that count events
  * (`Signal.count`, `Signal.ratio`) take one of these.
  */
sealed abstract class EventDef[A](
    name: String,
    kind: ValueKind[A],
    description: Option[String],
    unit: Option[String]
) extends MetricDef[A](name, kind, description, unit)

/** A metric with a value at every instant: a [[GaugeDef]] or an [[UpDownCounterDef]]. Queried by its value within a
  * window (last, average, min, max) rather than by events.
  */
sealed abstract class LevelDef[A](
    name: String,
    kind: ValueKind[A],
    description: Option[String],
    unit: Option[String]
) extends MetricDef[A](name, kind, description, unit)

/** A monotonic counter. Created at runtime via [[CounterAlgebra.counter]].
  *
  * {{{
  * object WebhookHandlerResult extends CounterDef[Long]("billing_service.webhook_handler_result", ValueKind.LongKind):
  *   val handler = label[Handler]("handler")
  *   val outcome = label[Outcome]("outcome")
  * }}}
  */
abstract class CounterDef[A](
    name: String,
    kind: ValueKind[A],
    description: Option[String] = None,
    unit: Option[String] = None
) extends EventDef[A](name, kind, description, unit):
  override def toString: String = s"CounterDef($name)"

/** A gauge: the last recorded value of each label set, e.g. a temperature or a queue length sampled from elsewhere.
  * Created at runtime via [[GaugeAlgebra.gauge]].
  *
  * {{{
  * object QueueDepth extends GaugeDef[Long]("queue.depth", ValueKind.LongKind):
  *   val queue = label[Queue]("queue")
  * }}}
  */
abstract class GaugeDef[A](
    name: String,
    kind: ValueKind[A],
    description: Option[String] = None,
    unit: Option[String] = None
) extends LevelDef[A](name, kind, description, unit):
  override def toString: String = s"GaugeDef($name)"

/** A counter that can go down: its value is the sum of everything added, e.g. open connections or queued items.
  * Created at runtime via [[UpDownCounterAlgebra.upDownCounter]].
  *
  * {{{
  * object ActiveRequests extends UpDownCounterDef[Long]("http.server.active_requests", ValueKind.LongKind):
  *   val route = label[Route]("route")
  * }}}
  */
abstract class UpDownCounterDef[A](
    name: String,
    kind: ValueKind[A],
    description: Option[String] = None,
    unit: Option[String] = None
) extends LevelDef[A](name, kind, description, unit):
  override def toString: String = s"UpDownCounterDef($name)"

/** Histogram bucket boundaries with the [[ValueKind]] they are recorded with. Given in the metric's own type and
  * converted with the kind, so `Milliseconds(50)` works for a histogram recorded in seconds. Only created via
  * [[Buckets.from]]: the converted boundaries are non-empty, finite and strictly increasing.
  */
final class Buckets[A] private (val kind: ValueKind[A], val bounds: Vector[Double]):
  override def toString: String = s"Buckets(${bounds.mkString(", ")})"

object Buckets:
  def from[A](kind: ValueKind[A])(boundaries: A*): Either[String, Buckets[A]] =
    val bounds = boundaries.iterator.map(kind.toDouble).toVector
    if bounds.isEmpty then Left("histogram needs at least one bucket boundary")
    else if !bounds.forall(java.lang.Double.isFinite) then Left(s"bucket boundaries must be finite, got ${bounds.mkString(", ")}")
    else if !bounds.zip(bounds.drop(1)).forall(_ < _) then
      Left(s"bucket boundaries must be strictly increasing, got ${bounds.mkString(", ")}")
    else Right(new Buckets(kind, bounds))

  /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
  def unsafeFrom[A](kind: ValueKind[A])(boundaries: A*): Buckets[A] =
    from(kind)(boundaries*).fold(e => throw IllegalArgumentException(e), identity)

/** A histogram with explicit bucket boundaries, recorded with the [[Buckets.kind]]. Created at runtime via
  * [[HistogramAlgebra.histogram]].
  *
  * {{{
  * object RequestDuration
  *     extends HistogramDef[Double](
  *       "http.server.duration",
  *       Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("s"))(0.05, 0.1, 0.3, 1.0)
  *     ):
  *   val route = label[Route]("route")
  * }}}
  */
abstract class HistogramDef[A](
    name: String,
    val buckets: Buckets[A],
    description: Option[String] = None,
    unit: Option[String] = None
) extends EventDef[A](name, buckets.kind, description, unit):
  /** Upper bounds of the finite buckets, in the recorded unit. An implicit `+Inf` bucket follows the last one. */
  final def bounds: Vector[Double] = buckets.bounds

  /** Each label set exports one series per bucket (including `+Inf`), plus `_sum` and `_count`. */
  override def maxSeries: Option[BigInt] = maxLabelSets.map(_ * (bounds.size + 3))

  override def toString: String = s"HistogramDef($name)"
