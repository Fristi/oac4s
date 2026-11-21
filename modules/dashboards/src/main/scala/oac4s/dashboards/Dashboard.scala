package oac4s.dashboards

import oac4s.MetricDef
import oac4s.signal.Signal
import scala.concurrent.duration.*

/** Backend-neutral dashboard: rows of widgets over metric definitions, filtered by [[Variable]]s on shared label
  * keys. Only built through [[Dashboard.from]] (or `unsafeFrom`), so every value is valid: in particular every
  * widget's metric has a label for every variable that applies to it.
  *
  * {{{
  * Dashboard.unsafeFrom(
  *   uid       = "billing",
  *   title     = "Billing",
  *   variables = List(Variable(EnvKey), Variable(TenantKey)),
  *   rows      = List(Row("Webhooks", List(
  *     Widget.TimeSeries("Throughput", List(Series.rate(Results)(Filter.All(), Results.outcome))),
  *     Widget.forAlert(BillingAlerts.failureRate)
  *   )))
  * )
  * }}}
  */
final case class Dashboard private (
    uid: String,
    title: String,
    rows: List[Row],
    variables: List[Variable[?]],
    tags: List[String],
    description: Option[String],
    timeRange: FiniteDuration,
    refresh: Option[FiniteDuration]
):
  /** The variables that filter `widget`'s queries. */
  def variablesFor(widget: Widget): List[Variable[?]] =
    if widget.metrics.isEmpty then Nil else variables.filterNot(v => widget.ignoreVariables.contains(v.key))

object Dashboard:
  val GridColumns = 24

  def from(
      uid: String,
      title: String,
      rows: List[Row],
      variables: List[Variable[?]] = Nil,
      tags: List[String] = Nil,
      description: Option[String] = None,
      timeRange: FiniteDuration = 6.hours,
      refresh: Option[FiniteDuration] = Some(1.minute)
  ): Either[String, Dashboard] =
    val d      = new Dashboard(uid, title, rows, variables, tags, description, timeRange, refresh)
    val errors = dashboardErrors(d) ++ variables.flatMap(variableErrors) ++ rows.flatMap(rowErrors(d, _))
    Either.cond(errors.isEmpty, d, errors.mkString(s"dashboard '$uid': ", "; ", ""))

  /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
  def unsafeFrom(
      uid: String,
      title: String,
      rows: List[Row],
      variables: List[Variable[?]] = Nil,
      tags: List[String] = Nil,
      description: Option[String] = None,
      timeRange: FiniteDuration = 6.hours,
      refresh: Option[FiniteDuration] = Some(1.minute)
  ): Dashboard =
    from(uid, title, rows, variables, tags, description, timeRange, refresh)
      .fold(msg => throw IllegalArgumentException(msg), identity)

  private def dashboardErrors(d: Dashboard): List[String] =
    def dupes(xs: List[String]) = xs.groupBy(identity).collect { case (x, vs) if vs.size > 1 => x }.toList.sorted
    List(
      Option.when(d.uid.isEmpty)("uid must not be empty"),
      Option.when(!d.uid.matches("[a-zA-Z0-9_-]{0,40}"))(s"uid must be at most 40 of [a-zA-Z0-9_-], got '${d.uid}'"),
      Option.when(d.title.isEmpty)("title must not be empty"),
      Option.when(d.timeRange.toMillis <= 0)(s"timeRange must be positive, got ${d.timeRange}"),
      d.refresh.collect { case r if r.toSeconds < 1 => s"refresh must be at least 1s, got $r" },
      Option.when(d.variables.map(_.key).distinct.size != d.variables.size)("each label key can only have one variable"),
      dupes(d.variables.map(_.name)).headOption.map(_ => s"duplicate variable names: ${dupes(d.variables.map(_.name)).mkString(", ")}")
    ).flatten

  private def variableErrors(v: Variable[?]): List[String] =
    List(
      Option.when(!v.multi && v.defaults.size > 1)(s"variable ${v.name}: only one default without multi"),
      Option.when(v.options.exists(_.isEmpty))(s"variable ${v.name}: label key has no values")
    ).flatten

  private def rowErrors(d: Dashboard, row: Row): List[String] =
    val repeat = row.repeat.toList.flatMap { v =>
      List(
        Option.when(!d.variables.exists(_ eq v))(s"row '${row.title}' repeats ${v.name}, which is not a dashboard variable"),
        Option.when(!v.multi && !v.includeAll)(s"row '${row.title}' repeats ${v.name}, which allows only one value")
      ).flatten
    }
    repeat ++ row.widgets.flatMap(w => widgetErrors(d, w).map(e => s"widget '${w.title}': $e"))

  private def widgetErrors(d: Dashboard, w: Widget): List[String] =
    val layout = List(
      Option.when(w.width < 1 || w.width > GridColumns)(s"width must be in 1..$GridColumns, got ${w.width}"),
      Option.when(w.height < 1)(s"height must be positive, got ${w.height}")
    ).flatten
    val scope = for
      v <- d.variablesFor(w)
      m <- w.metrics.distinct
      if !m.labels.exists(_.shared.exists(_ eq v.key))
    yield s"metric ${m.name} has no label of key '${v.key.key}' for variable ${v.name} (declare one, or ignore the variable)"
    val content = w match
      case ts: Widget.TimeSeries =>
        val units = ts.series.map(_.unit).distinct
        List(
          Option.when(ts.series.isEmpty)("needs at least one series"),
          Option.when(units.size > 1)(s"series have different units: ${units.mkString(", ")}")
        ).flatten ++ ts.series.flatMap(seriesErrors) ++ thresholdErrors(ts.thresholds, units.headOption)
      case s: Widget.Stat => seriesErrors(s.series) ++ thresholdErrors(s.thresholds, Some(s.series.unit))
      case _: Widget.Heatmap | _: Widget.Text => Nil
    layout ++ scope ++ content

  private def seriesErrors(s: Series): List[String] =
    val names   = s.metrics.map(_.name).mkString(", ")
    val foreign = s.by.filterNot(s.signal.groupable).map(g => s"${Signal.key(g)} is not a label of $names")
    val leafless = Option.when(s.signal.leaves.isEmpty)("the signal needs at least one metric").toList
    val window = s.window match
      case Window.Fixed(w) if w.toMillis <= 0 => List(s"window must be at least 1ms, got $w")
      case _                                  => Nil
    val open   = s.by.filter(g => Signal.values(g).isEmpty).map(Signal.key)
    val orZero = Option.when(open.nonEmpty && s.signal.usesOrZero)(s"orZero needs closed grouping labels, open: ${open.mkString(", ")}")
    s.signal.validate ++ leafless ++ foreign ++ window ++ orZero

  private def thresholdErrors(ts: List[Threshold], unit: Option[ValueUnit]): List[String] =
    ts.collect {
      case t if !java.lang.Double.isFinite(t.value) => s"thresholds must be finite, got ${t.value}"
      case t if t.unit.exists(u => unit.exists(_ != u)) =>
        s"threshold ${t.value} is in ${t.unit.get}, but the series are in ${unit.get}"
    }
