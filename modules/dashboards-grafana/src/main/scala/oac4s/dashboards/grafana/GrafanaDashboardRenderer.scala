package oac4s.dashboards.grafana

import com.grafana.foundation.cog.Builder
import com.grafana.foundation.common.{BigValueGraphMode, GraphThresholdsStyleConfigBuilder, GraphThresholdsStyleMode, HeatmapCellLayout, ReduceDataOptionsBuilder}
import com.grafana.foundation.dashboard.{CustomVariableBuilder, QueryVariableBuilder, VariableModel, VariableRefresh, VariableSort, DashboardBuilder, DashboardDashboardTimeBuilder, GridPos, Panel, RowBuilder, StringOrArrayOfString, StringOrMap, ThresholdsConfigBuilder, ThresholdsMode, VariableOption, Dashboard as GDashboard, Threshold as GThreshold}
import com.grafana.foundation.heatmap.{FilterValueRangeBuilder, HeatmapColorMode, HeatmapColorOptionsBuilder, HeatmapColorScale, HeatmapPanelBuilder, RowsHeatmapOptionsBuilder, YAxisConfigBuilder}
import com.grafana.foundation.stat.StatPanelBuilder
import com.grafana.foundation.text.{TextMode, TextPanelBuilder}
import com.grafana.foundation.timeseries.TimeseriesPanelBuilder
import com.grafana.relocated.jackson.databind.ObjectMapper
import oac4s.alerts.Severity
import oac4s.dashboards.*
import oac4s.grafana.GrafanaDatasource
import oac4s.promql.PromQL
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/** Renders a [[Dashboard]] with the Grafana Foundation SDK. Every widget queries `datasource` in its own language
  * (see [[SeriesQuery]]); dashboard variables become custom variables listing the label key's closed value set, or query variables
  * looking up the values of an open key.
  *
  * Widgets are placed explicitly: each row starts on a new line, widgets flow left to right and wrap at 24
  * columns, so the output is deterministic.
  */
final class GrafanaDashboardRenderer[D <: GrafanaDatasource](datasource: D)(using query: SeriesQuery[D])
    extends DashboardRenderer[GDashboard]:
  import GrafanaDashboardRenderer.*

  /** `v` as a Grafana variable: its closed values, or a lookup on the dashboard's metrics for an open key. */
  private def variable(d: Dashboard, v: Variable[?], before: List[Variable[?]]): Builder[VariableModel] =
    v.options match
      case Some(values) => GrafanaDashboardRenderer.variable(v, values)
      case None =>
        val metrics = d.rows.flatMap(_.widgets).filter(w => d.variablesFor(w).exists(_ eq v)).flatMap(_.metrics)
        GrafanaDashboardRenderer.queryVariable(v, datasource, query.variableValues(datasource, v, metrics, before))

  def render(d: Dashboard): GDashboard =
    val builder = DashboardBuilder(d.title)
      .uid(d.uid)
      .tags(d.tags.asJava)
      .time(DashboardDashboardTimeBuilder().from(s"now-${PromQL.duration(d.timeRange)}").to("now"))
    d.description.foreach(builder.description)
    d.refresh.foreach(r => builder.refresh(PromQL.duration(r)))
    d.variables.zipWithIndex.foreach((v, i) => builder.withVariable(variable(d, v, d.variables.take(i))))

    var y  = 0
    var id = 0
    def nextId() = { id += 1; id }
    d.rows.foreach { row =>
      val rowBuilder = RowBuilder(row.title)
        .id(nextId())
        .collapsed(row.collapsed)
        .gridPos(GridPos(1, Dashboard.GridColumns, 0, y, false))
      row.repeat.foreach(v => rowBuilder.repeat(v.name))
      y += 1
      val (positions, bottom) = layout(row.widgets, y)
      val panels              = row.widgets.zip(positions).map((w, pos) => panel(d, w, pos, nextId()))
      if row.collapsed then
        panels.foreach(rowBuilder.withPanel)
        builder.withRow(rowBuilder)
      else
        builder.withRow(rowBuilder)
        panels.foreach(builder.withPanel)
        y = bottom
    }
    builder.build()

  /** JSON model of the dashboard. */
  def renderJson(d: Dashboard): String = render(d).toJSON

  /** Body for Grafana's `POST /api/dashboards/db`. */
  def provisioningJson(d: Dashboard, folderUid: Option[String] = None, overwrite: Boolean = true): String =
    val body = mapper.createObjectNode()
    body.set("dashboard", mapper.readTree(renderJson(d)))
    folderUid.foreach(body.put("folderUid", _))
    body.put("overwrite", overwrite)
    mapper.writeValueAsString(body)

  def writeTo(path: Path, d: Dashboard): Path =
    Files.writeString(path, renderJson(d), StandardCharsets.UTF_8)

  private def panel(d: Dashboard, w: Widget, pos: GridPos, id: Int): Builder[Panel] =
    val scope = d.variablesFor(w)
    w match
      case ts: Widget.TimeSeries =>
        val p = TimeseriesPanelBuilder()
          .id(id)
          .title(ts.title)
          .gridPos(pos)
          .datasource(datasource.ref)
          .unit(unit(ts.series.head.unit))
          .targets(ts.series.zipWithIndex.map((s, i) => query.series(datasource, s, scope, refId(i))).asJava)
        ts.description.foreach(p.description)
        if ts.thresholds.nonEmpty then
          p.thresholds(thresholds(ts.thresholds))
            .thresholdsStyle(GraphThresholdsStyleConfigBuilder().mode(GraphThresholdsStyleMode.DASHED))
        p
      case s: Widget.Stat =>
        val p = StatPanelBuilder()
          .id(id)
          .title(s.title)
          .gridPos(pos)
          .datasource(datasource.ref)
          .unit(unit(s.series.unit))
          .graphMode(BigValueGraphMode.AREA)
          .reduceOptions(ReduceDataOptionsBuilder().calcs(List(calc(s.reduce)).asJava).values(false))
          .withTarget(query.series(datasource, s.series, scope, refId(0)))
        s.description.foreach(p.description)
        if s.thresholds.nonEmpty then p.thresholds(thresholds(s.thresholds))
        p
      case h: Widget.Heatmap =>
        val p = HeatmapPanelBuilder()
          .id(id)
          .title(h.title)
          .gridPos(pos)
          .datasource(datasource.ref)
          .calculate(false)
          // The SDK defaults `filterValues` to `{le: 0, ge: 0}` (hides every cell) and color `min`/`max` to 0,
          // so set Grafana's own defaults explicitly.
          .filterValues(FilterValueRangeBuilder().le(1e-9f))
          .color(
            HeatmapColorOptionsBuilder()
              .mode(HeatmapColorMode.SCHEME)
              .scheme("Oranges")
              .fill("dark-orange")
              .scale(HeatmapColorScale.EXPONENTIAL)
              .exponent(0.5f)
              .steps(64L)
              .reverse(false)
          )
          .rowsFrame(RowsHeatmapOptionsBuilder().layout(HeatmapCellLayout.LE))
          .yAxis(YAxisConfigBuilder().unit(unit(ValueUnit.Measured(h.histogram.effectiveUnit))))
          .withTarget(query.buckets(datasource, h.histogram, h.filter, scope, refId(0)))
        h.description.foreach(p.description)
        p
      case t: Widget.Text =>
        TextPanelBuilder().id(id).title(t.title).gridPos(pos).mode(TextMode.MARKDOWN).content(t.markdown)

object GrafanaDashboardRenderer:
  private val mapper = ObjectMapper()

  /** Query ref ids `A`..`Z`, then `AA`, `AB`, ... */
  def refId(i: Int): String =
    if i < 26 then ('A' + i).toChar.toString else refId(i / 26 - 1) + refId(i % 26)

  /** Positions of `widgets` starting at row `top`, and the first free row below them. */
  def layout(widgets: List[Widget], top: Int): (List[GridPos], Int) =
    val (positions, x, y, rowHeight) = widgets.foldLeft((Vector.empty[GridPos], 0, top, 0)) {
      case ((acc, x, y, h), w) =>
        val (x0, y0, h0) = if x + w.width > Dashboard.GridColumns then (0, y + h, 0) else (x, y, h)
        (acc :+ GridPos(w.height, w.width, x0, y0, false), x0 + w.width, y0, h0.max(w.height))
    }
    (positions.toList, y + rowHeight)

  /** Grafana unit id for a [[ValueUnit]]. UCUM units without a Grafana equivalent are shown as a suffix. */
  def unit(u: ValueUnit): String = u match
    case ValueUnit.Events         => "short"
    case ValueUnit.PerSecond      => "ops"
    case ValueUnit.Fraction       => "percentunit"
    case ValueUnit.Measured(None) => "short"
    case ValueUnit.Number         => "short"
    case ValueUnit.Measured(Some(ucum)) =>
      ucumUnits.getOrElse(ucum, s"suffix: ${ucum.stripPrefix("{").stripSuffix("}")}")

  private val ucumUnits: Map[String, String] = Map(
    "1" -> "none", "%" -> "percent",
    "ns" -> "ns", "us" -> "µs", "ms" -> "ms", "s" -> "s", "min" -> "m", "h" -> "h", "d" -> "d",
    "By" -> "bytes", "KiBy" -> "kbytes", "MiBy" -> "mbytes", "GiBy" -> "gbytes", "TiBy" -> "tbytes",
    "kBy" -> "deckbytes", "KBy" -> "deckbytes", "MBy" -> "decmbytes", "GBy" -> "decgbytes", "TBy" -> "dectbytes",
    "bit" -> "bits", "By/s" -> "Bps", "bit/s" -> "bps",
    "Hz" -> "hertz", "V" -> "volt", "A" -> "amp", "W" -> "watt", "J" -> "joule", "Cel" -> "celsius"
  )

  def calc(r: Reduce): String = r match
    case Reduce.Last => "lastNotNull"
    case Reduce.Mean => "mean"
    case Reduce.Max  => "max"
    case Reduce.Min  => "min"
    case Reduce.Sum  => "sum"

  def color(s: Severity): String = s match
    case Severity.Warning  => "orange"
    case Severity.Critical => "red"

  /** Absolute steps: green below the lowest threshold, then each threshold's severity colour. */
  def thresholds(ts: List[Threshold]): ThresholdsConfigBuilder =
    val steps = GThreshold(null, "green") :: ts.sortBy(_.value).map(t => GThreshold(t.value, color(t.severity)))
    ThresholdsConfigBuilder().mode(ThresholdsMode.ABSOLUTE).steps(steps.asJava)

  /** A custom variable listing the key's closed value set; `All` matches any value (`.*`). */
  def variable(v: Variable[?], values: List[String]): CustomVariableBuilder =
    val all      = Option.when(v.includeAll)(option("All", "$__all", selected = false))
    val selected = if v.defaultValues.nonEmpty then v.defaultValues.toSet else if v.includeAll then Set.empty else values.take(1).toSet
    val options  = all.toList ++ values.map(o => option(o, o, selected(o)))
    val current  = currentOption(v, values.filter(selected))
    CustomVariableBuilder(v.name)
      .label(v.title)
      .values(StringOrMap.createString(values.map(_.replace(",", "\\,")).mkString(",")))
      .multi(v.multi)
      .includeAll(v.includeAll)
      .allValue(".*")
      .options(options.asJava)
      .current(current)

  /** A query variable looking up an open key's values with `query`, refreshed with the time range. Defaults are
    * preselected; without them `All` (or the first value Grafana finds, without `includeAll`).
    */
  def queryVariable(v: Variable[?], datasource: GrafanaDatasource, query: String): QueryVariableBuilder =
    val b = QueryVariableBuilder(v.name)
      .label(v.title)
      .datasource(datasource.ref)
      .query(StringOrMap.createString(query))
      .definition(query)
      .refresh(VariableRefresh.ON_TIME_RANGE_CHANGED)
      .sort(VariableSort.ALPHABETICAL_ASC)
      .multi(v.multi)
      .includeAll(v.includeAll)
      .allValue(".*")
    if v.defaultValues.nonEmpty || v.includeAll then b.current(currentOption(v, v.defaultValues)) else b

  private def currentOption(v: Variable[?], selected: List[String]): VariableOption =
    if selected.isEmpty then option("All", "$__all", selected = true)
    else if v.multi then
      val vs = StringOrArrayOfString.createArrayOfString(selected.asJava)
      VariableOption(true, vs, vs)
    else option(selected.head, selected.head, selected = true)

  private def option(text: String, value: String, selected: Boolean): VariableOption =
    VariableOption(selected, StringOrArrayOfString.createString(text), StringOrArrayOfString.createString(value))
