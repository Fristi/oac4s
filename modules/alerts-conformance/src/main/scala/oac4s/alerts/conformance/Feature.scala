package oac4s.alerts.conformance

import oac4s.alerts.OnMissingData

/** A capability a scenario exercises. Backends declare the ones they knowingly diverge on as gaps, which turns the
  * affected scenarios into ignored tests that name the reason.
  */
enum Feature:
  case Count
  case Ratio
  case MinEvents
  case FractionAbove
  case Quantile(q: Double)
  case Mean
  case ComparatorBelow
  case PendingFor
  case FilterNotEq
  case FilterIn
  /** A signal whose series never existed. */
  case AbsentSeries
  case Max
  case GroupBy
  case OnMissing(option: OnMissingData)
