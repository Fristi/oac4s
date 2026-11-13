package oac4s.filter

import oac4s.{Label, LabelValue}

/** Backend-neutral label matcher AST over the labels of metric `M`. Matchers hold [[LabelValue]]s, which can only
  * be built from a label's closed value set, so raw strings cannot leak into queries. Backends (PromQL, ...)
  * translate it to their own query language.
  */
enum Filter[M]:
  case Eq(value: LabelValue[M])
  case NotEq(value: LabelValue[M])
  case In(key: String, values: List[LabelValue[M]])
  case And(left: Filter[M], right: Filter[M])
  case All()

  def &&(other: Filter[M]): Filter[M] = (this, other) match
    case (All(), f) => f
    case (f, All()) => f
    case (a, b)     => And(a, b)

  /** Flattened list of atomic matchers (everything is a conjunction). */
  def atoms: List[Filter[M]] = this match
    case And(l, r) => l.atoms ++ r.atoms
    case All()     => Nil
    case other     => List(other)

extension [M, V](l: Label[M, V])
  def ===(value: V): Filter[M]  = Filter.Eq(l := value)
  def =!=(value: V): Filter[M]  = Filter.NotEq(l := value)
  def in(values: V*): Filter[M] = Filter.In(l.key, values.map(l := _).toList)
