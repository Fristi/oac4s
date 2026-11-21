package oac4s.dashboards.grafana

import com.grafana.foundation.cog.Builder
import com.grafana.foundation.cog.variants.Dataquery
import com.grafana.foundation.prometheus.{DataqueryBuilder, PromQueryFormat}
import oac4s.{EventDef, HistogramDef, LevelDef, MetricDef}
import oac4s.dashboards.{Series, Variable, Window}
import oac4s.filter.Filter
import oac4s.grafana.GrafanaDatasource
import oac4s.promql.{PromQL, PromQLSignal, PrometheusNaming, Range, Shape}
import oac4s.signal.Signal

/** Compiles dashboard series into the query model of data source `D`. `scope` are the dashboard variables that
  * filter the query.
  */
trait SeriesQuery[D <: GrafanaDatasource]:
  def series(datasource: D, series: Series, scope: List[Variable[?]], refId: String): Builder[Dataquery]

  /** Per-bucket rates of a histogram, for a heatmap. */
  def buckets(datasource: D, histogram: HistogramDef[?], filter: Filter[?], scope: List[Variable[?]], refId: String): Builder[Dataquery]

  /** Query listing the values of an open variable seen on `metrics`, narrowed by the variables before it (`scope`). */
  def variableValues(datasource: D, variable: Variable[?], metrics: List[MetricDef[?]], scope: List[Variable[?]]): String

object SeriesQuery:
  /** Grafana picks a range of at least four scrape intervals, matching the zoom level. */
  val RateInterval = "$__rate_interval"

  given SeriesQuery[GrafanaDatasource.Prometheus] with
    def variableValues(ds: GrafanaDatasource.Prometheus, v: Variable[?], metrics: List[MetricDef[?]], scope: List[Variable[?]]): String =
      PromQLSeries.labelValues(v, metrics, scope)

    def series(ds: GrafanaDatasource.Prometheus, s: Series, scope: List[Variable[?]], refId: String): Builder[Dataquery] =
      DataqueryBuilder()
        .datasource(ds.ref)
        .expr(PromQLSeries.expr(s, scope))
        .legendFormat(PromQLSeries.legend(s))
        .range()
        .refId(refId)

    def buckets(
        ds: GrafanaDatasource.Prometheus,
        h: HistogramDef[?],
        f: Filter[?],
        scope: List[Variable[?]],
        refId: String
    ): Builder[Dataquery] =
      DataqueryBuilder()
        .datasource(ds.ref)
        .expr(PromQL.buckets(h, f, Shape(Range.Raw(RateInterval), scope = PromQLSeries.matchers(scope), perSecond = true)))
        .legendFormat("{{le}}")
        .format(PromQueryFormat.HEATMAP)
        .range()
        .refId(refId)

/** PromQL for dashboard series. */
object PromQLSeries:
  /** One regex matcher per variable, e.g. `tenant=~"$tenant"`; Grafana expands multiple values and `All` (`.*`). */
  def matchers(scope: List[Variable[?]]): List[String] =
    scope.map(v => s"${PrometheusNaming.labelName(v.key.key)}=~${PromQL.quote("$" + v.name)}")

  /** `label_values({__name__=~"m1|m2", <scope>}, key)`: the values of `v`'s label on `metrics`. */
  def labelValues(v: Variable[?], metrics: List[MetricDef[?]], scope: List[Variable[?]]): String =
    val names    = metrics.map(seriesName).distinct.map(PromQL.escapeRegex)
    val selector = (s"__name__=~${PromQL.quote(names.mkString("|"))}" :: matchers(scope)).mkString(",")
    s"label_values({$selector}, ${PrometheusNaming.labelName(v.key.key)})"

  /** A series every label set of `m` reports on. */
  def seriesName(m: MetricDef[?]): String = m match
    case e: EventDef[?] => PrometheusNaming.eventsName(e)
    case l: LevelDef[?] => PrometheusNaming.levelName(l)

  def expr(s: Series, scope: List[Variable[?]]): String =
    val range = s.window match
      case Window.Auto      => Range.Raw(SeriesQuery.RateInterval)
      case Window.Fixed(w)  => Range.Fixed(w)
    val shape = Shape(range, by = s.by.map(g => PrometheusNaming.labelName(Signal.key(g))), scope = matchers(scope), perSecond = s.perSecond, expected = Signal.expectedGroups(s.by))
    PromQLSignal.unsafeSignal(s.signal, shape) // `expected` always set

  /** The legend prefix followed by the values of the grouping labels. Without a prefix, the signal is named
    * (`p99`, `mean`, ...), except for grouped counts, whose label values say it all.
    */
  def legend(s: Series): String =
    val unnamed = s.by.nonEmpty && s.signal.isInstanceOf[Signal.Count[?]]
    val prefix  = s.legend.orElse(Option.unless(unnamed)(name(s.signal)))
    (prefix.toList ++ s.by.map(g => s"{{${PrometheusNaming.labelName(Signal.key(g))}}}")).mkString(" ")

  def name(signal: Signal): String = signal match
    case Signal.Count(m, _)            => m.name
    case Signal.Ratio(_, _, _)         => "ratio"
    case Signal.FractionAbove(_, _, b) => s"> ${PromQL.num(b)}"
    case Signal.Quantile(_, _, q)      => s"p${PromQL.num(BigDecimal(q * 100).setScale(6, BigDecimal.RoundingMode.HALF_UP).toDouble)}"
    case Signal.Mean(_, _)             => "mean"
    case Signal.Max(_, _)              => "max"
    case Signal.Sum(h, _)              => s"sum ${h.name}"
    case Signal.Last(m, _)             => s"last ${m.name}"
    case Signal.AvgOverTime(m, _)      => s"avg ${m.name}"
    case Signal.MaxOverTime(m, _)      => s"max ${m.name}"
    case Signal.MinOverTime(m, _)      => s"min ${m.name}"
    case _                             => "expr"
