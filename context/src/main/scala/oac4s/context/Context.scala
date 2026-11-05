package oac4s.context

import oac4s.{CounterDef, LabelKey, LabelValue}

/** A shared label key with an encoded value from its closed set. Only created via `key := value`. */
final class ContextValue private[context] (val key: LabelKey[?], val value: String):
  override def toString: String = s"ContextValue(${key.key},$value)"

extension [V](key: LabelKey[V])
  /** A value for `key` to put in scope with [[LabelScope.scoped]]. */
  def :=(value: V): ContextValue = new ContextValue(key, key.codec.encode(value))

/** Immutable set of shared label values currently in scope. Keys are compared by identity. */
final class ContextLabels private (private val underlying: Map[LabelKey[?], String]):
  /** Adds `values`; on a repeated key the value given here (the inner scope) wins. */
  def ++(values: ContextValue*): ContextLabels =
    new ContextLabels(values.foldLeft(underlying)((m, v) => m.updated(v.key, v.value)))

  def get(key: LabelKey[?]): Option[String] = underlying.get(key)

  /** The labels of `definition` declared from a shared key that has a value in scope; others are omitted. */
  def labelsFor(definition: CounterDef[?]): List[LabelValue[definition.type]] =
    definition.labels.flatMap(l => l.shared.flatMap(get).map(new LabelValue[definition.type](l.key, _)))

  /** Key name -> encoded value; for debugging and assertions. */
  def toMap: Map[String, String] = underlying.map((k, v) => k.key -> v)

  override def equals(other: Any): Boolean = other match
    case c: ContextLabels => c.underlying == underlying
    case _                => false
  override def hashCode: Int    = underlying.##
  override def toString: String = toMap.mkString("ContextLabels(", ", ", ")")

object ContextLabels:
  val empty: ContextLabels = new ContextLabels(Map.empty)

/** Access to the [[ContextLabels]] of the current fiber. Implementations live in the effect-system modules
  * (`IOLocal`, cats-mtl `Local`, ZIO `FiberRef`, ...).
  */
trait LabelScope[F[_]]:
  /** Reads the labels currently in scope and continues with `f`. */
  def withCurrent[A](f: ContextLabels => F[A]): F[A]

  /** Runs `fa` with `values` added to the current scope; the outer scope is unaffected. */
  def scoped[A](values: ContextValue*)(fa: F[A]): F[A]
