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
  /** Grouping by an open (`String`) label with a dotted key: only observed groups exist. */
  case OpenGroupBy
  case OnMissing(option: OnMissingData)
  /** `+ - * /` between signals and constants. */
  case Arithmetic
  /** Composites over several metrics, matched on shared label keys. */
  case CrossMetric
  /** `abs`, `log2`, `log10`, `clamp_min`, `clamp_max`. */
  case ScalarFn
  /** `orZero`: a default of zero where a leaf has no value. */
  case OrZero
  /** Events per time unit. */
  case PerUnit
  /** A signal as it was some time ago. */
  case TimeShift
  /** The sum of a histogram's observations. */
  case HistogramSum
  /** An alert on a composite signal ([[oac4s.alerts.Alert.Expr]]). */
  case ExprAlert
  /** Gauges: the last recorded value. */
  case Gauge
  /** Up-down counters: the sum of positive and negative amounts. */
  case UpDownCounter
  /** The average value of a gauge or up-down counter within the window. */
  case LevelAvg
  /** The largest or smallest value of a gauge or up-down counter within the window. */
  case LevelExtrema
  /** A composite mixing event (count) and level (gauge) leaves. */
  case MixedTimeAggregation
