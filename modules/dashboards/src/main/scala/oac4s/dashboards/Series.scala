package oac4s.dashboards

import oac4s.{EventDef, Label, LabelKey, MetricDef}
import oac4s.filter.Filter
import oac4s.signal.Signal
import scala.concurrent.duration.FiniteDuration

/** A dashboard-wide filter on a shared label dimension (env, tenant, region, ...): the contextual values that
  * application code puts in scope with `LabelScope.scoped`. Its options are the closed value set of `key`, so the
  * dashboard needs no query to list them; for an open key (`LabelKey[String]`) the backend queries the values.
  *
  * Every widget's metric must declare a label of `key` (with `label(key)`), or the widget must opt out with
  * `ignoreVariables`; [[Dashboard.from]] checks this.
  *
  * @param defaults initially selected values; empty selects all (or the first value without `includeAll`)
  */
final class Variable[V] private (
    val key: LabelKey[V],
    val title: String,
    val multi: Boolean,
    val includeAll: Boolean,
    val defaults: List[V]
):
  /** Variable name: the key with characters other than `[a-zA-Z0-9_]` replaced by `_`. */
  def name: String = key.key.replaceAll("[^a-zA-Z0-9_]", "_")

  /** Every value the variable can take, encoded as on the wire; `None` for an open key, whose values the backend
    * looks up.
    */
  def options: Option[List[String]] = key.codec.encodedValues

  def defaultValues: List[String] = defaults.map(key.codec.encode)

  override def toString: String = s"Variable(${key.key})"

object Variable:
  def apply[V](
      key: LabelKey[V],
      title: Option[String] = None,
      multi: Boolean = true,
      includeAll: Boolean = true,
      defaults: List[V] = Nil
  ): Variable[V] =
    new Variable(key, title.getOrElse(key.key), multi, includeAll, defaults)

/** Range each point of a series is computed over. */
enum Window:
  /** Chosen by the backend from the zoom level (Grafana's `$__rate_interval`). */
  case Auto
  case Fixed(window: FiniteDuration)

/** The kind of value a series plots; widgets show one kind (one axis unit). */
enum ValueUnit:
  /** Number of events per point's window. */
  case Events
  /** Events per second. */
  case PerSecond
  /** A fraction in `[0, 1]`. */
  case Fraction
  /** A value in the metric's own unit (UCUM, e.g. `s`, `By`), if known. */
  case Measured(ucum: Option[String])
  /** A number without a known unit, e.g. an arithmetic composite of signals. */
  case Number

/** One plotted query: a [[Signal]] evaluated over time, optionally kept apart by labels of its metric.
  *
  * {{{
  * Series.rate(Requests)(Requests.route === Route.Home, Requests.outcome)    // req/s, one line per outcome
  * Series.of(Signal.quantile(Duration)(0.99, Filter.All()))(Duration.route)  // p99 per route
  * Series.expr(Signal.sum(Bytes)(Filter.All()) / Signal.count(Requests)(Filter.All()))(Tenant)  // across metrics
  * }}}
  */
final case class Series private (
    signal: Signal,
    by: List[Signal.GroupBy],
    legend: Option[String],
    window: Window,
    perSecond: Boolean
):
  /** Metrics the signal reads. */
  def metrics: List[MetricDef[?]] = signal.metrics

  /** Legend prefix, followed by the values of the [[by]] labels. */
  def withLegend(text: String): Series = copy(legend = Some(text))

  /** Computes each point over a fixed window instead of [[Window.Auto]]. */
  def over(window: FiniteDuration): Series = copy(window = Window.Fixed(window))

  def unit: ValueUnit = signal match
    case _: Signal.Count[?]                   => if perSecond then ValueUnit.PerSecond else ValueUnit.Events
    case _: Signal.Fraction                   => ValueUnit.Fraction
    case m: Signal.Measure[?]                 => ValueUnit.Measured(m.metric.effectiveUnit)
    case s: Signal.Sum[?, ?]                  => ValueUnit.Measured(s.metric.effectiveUnit)
    case l: Signal.Level[?]                   => ValueUnit.Measured(l.metric.effectiveUnit)
    case Signal.Per(_, u) if u.toSeconds == 1 => ValueUnit.PerSecond
    case _                                    => ValueUnit.Number

object Series:
  /** `signal` over time, one line per combination of the `by` labels (labels of the signal's own metric). A count
    * is the number of events per point's window; use [[rate]] for events per second.
    */
  def of(signal: Signal.Leaf)(by: Label[signal.Metric, ?]*): Series =
    // Fractions and measures don't depend on the time unit, so they use the conventional `rate`.
    val perSecond = signal match
      case _: Signal.Count[?] | _: Signal.Sum[?, ?] | _: Signal.Level[?] => false
      case _                                                            => true
    new Series(signal, by.toList, None, Window.Auto, perSecond)

  /** A composite `signal` over time (see [[Signal]]), one line per combination of `by`: labels of its metric, or
    * shared label keys every metric of the signal declares. Counts inside are per point's window; use
    * [[Signal.perSecond]] for rates.
    */
  def expr(signal: Signal)(by: Signal.GroupBy*): Series =
    new Series(signal, by.toList, None, Window.Auto, perSecond = false)

  /** Events of `metric` matching `filter` per second: counter increments, or histogram observations. */
  def rate(metric: EventDef[?])(filter: Filter[metric.type], by: Label[metric.type, ?]*): Series =
    new Series(Signal.count(metric)(filter), by.toList, None, Window.Auto, perSecond = true)

  /** Events of `metric` matching `filter` per point's window. */
  def count(metric: EventDef[?])(filter: Filter[metric.type], by: Label[metric.type, ?]*): Series =
    new Series(Signal.count(metric)(filter), by.toList, None, Window.Auto, perSecond = false)
