package oac4s.dashboards

import oac4s.{HistogramDef, LabelKey, LevelDef, MetricDef}
import oac4s.alerts.{Alert, Percent, Severity}
import oac4s.filter.Filter
import oac4s.signal.Signal

/** A line on a widget at `value`, in the unit of the widget's series. `unit` is `None` for raw values that fit any
  * unit; otherwise [[Dashboard.from]] checks it matches the widget.
  */
final case class Threshold private (value: Double, severity: Severity, unit: Option[ValueUnit])

object Threshold:
  /** A value in the unit of `metric`, converted like recorded values: `Milliseconds(500)` on a histogram recorded
    * in seconds becomes `0.5`.
    */
  def of[A](metric: HistogramDef[A])(value: A, severity: Severity = Severity.Critical): Threshold =
    new Threshold(metric.kind.toDouble(value), severity, Some(ValueUnit.Measured(metric.effectiveUnit)))

  /** A value in the unit of a gauge or up-down counter, converted like recorded values. */
  def of[A](metric: LevelDef[A])(value: A, severity: Severity): Threshold =
    new Threshold(metric.kind.toDouble(value), severity, Some(ValueUnit.Measured(metric.effectiveUnit)))

  def of[A](metric: LevelDef[A])(value: A): Threshold = of(metric)(value, Severity.Critical)

  /** A fraction, for ratio series. */
  def percent(p: Percent, severity: Severity = Severity.Critical): Threshold =
    new Threshold(p.fraction, severity, Some(ValueUnit.Fraction))

  /** A raw number, shown as-is on any widget. */
  def raw(value: Double, severity: Severity = Severity.Critical): Threshold =
    new Threshold(value, severity, None)

  private[dashboards] def inUnit(value: Double, severity: Severity, unit: ValueUnit): Threshold =
    new Threshold(value, severity, Some(unit))

/** How a stat widget reduces a series to one number. */
enum Reduce:
  case Last, Mean, Max, Min, Sum

/** A tile on a dashboard: pure data, interpreted by a [[DashboardRenderer]]. Width is in grid columns (24 per row).
  * Widgets on metrics are filtered by all dashboard [[Variable]]s except those in `ignoreVariables`.
  */
sealed trait Widget:
  def title: String
  def width: Int
  def height: Int
  def ignoreVariables: Set[LabelKey[?]]

  /** The metrics queried by this widget. */
  def metrics: List[MetricDef[?]]

object Widget:
  /** Lines over time; all series must have the same [[ValueUnit]]. */
  final case class TimeSeries(
      title: String,
      series: List[Series],
      thresholds: List[Threshold] = Nil,
      description: Option[String] = None,
      width: Int = 12,
      height: Int = 8,
      ignoreVariables: Set[LabelKey[?]] = Set.empty
  ) extends Widget:
    def metrics: List[MetricDef[?]] = series.flatMap(_.metrics)

  /** One big number: the series reduced with `reduce`, coloured by `thresholds`. */
  final case class Stat(
      title: String,
      series: Series,
      reduce: Reduce = Reduce.Last,
      thresholds: List[Threshold] = Nil,
      description: Option[String] = None,
      width: Int = 6,
      height: Int = 4,
      ignoreVariables: Set[LabelKey[?]] = Set.empty
  ) extends Widget:
    def metrics: List[MetricDef[?]] = series.metrics

  /** Distribution of a histogram's observations over time, one cell per bucket. Build with [[heatmap]]. */
  final case class Heatmap private[Widget] (
      title: String,
      histogram: HistogramDef[?],
      filter: Filter[?],
      description: Option[String],
      width: Int,
      height: Int,
      ignoreVariables: Set[LabelKey[?]]
  ) extends Widget:
    def metrics: List[MetricDef[?]] = List(histogram)

  /** Markdown text, e.g. a runbook link. */
  final case class Text(title: String, markdown: String, width: Int = 24, height: Int = 3) extends Widget:
    def ignoreVariables: Set[LabelKey[?]] = Set.empty
    def metrics: List[MetricDef[?]]       = Nil

  def heatmap(histogram: HistogramDef[?])(
      title: String,
      filter: Filter[histogram.type] = Filter.All[histogram.type](),
      description: Option[String] = None,
      width: Int = 12,
      height: Int = 8,
      ignoreVariables: Set[LabelKey[?]] = Set.empty
  ): Heatmap =
    new Heatmap(title, histogram, filter, description, width, height, ignoreVariables)

  /** The signal an alert watches, over the alert's window, with its warning and critical thresholds. */
  def forAlert(
      alert: Alert,
      width: Int = 12,
      height: Int = 8,
      ignoreVariables: Set[LabelKey[?]] = Set.empty
  ): TimeSeries =
    val base = alert.signal match
      case l: Signal.Leaf => Series.of(l)()
      case s              => Series.expr(s)()
    val series = base.over(alert.window)
    TimeSeries(
      title = alert.description,
      series = List(series),
      thresholds = alert.thresholds.map((sev, t) => Threshold.inUnit(t, sev, series.unit)),
      description = Some(s"Alert ${alert.id}"),
      width = width,
      height = height,
      ignoreVariables = ignoreVariables
    )

/** A titled group of widgets, laid out left to right and wrapped at 24 columns. With `repeat`, the row is shown
  * once per selected value of that variable.
  */
final case class Row(
    title: String,
    widgets: List[Widget],
    collapsed: Boolean = false,
    repeat: Option[Variable[?]] = None
)

/** Renders a dashboard to a backend-specific artifact. */
trait DashboardRenderer[Out]:
  def render(dashboard: Dashboard): Out
