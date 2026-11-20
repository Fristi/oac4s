package oac4s.alerts.datadog

import oac4s.alerts.conformance.{Catalog, Feature}

/** Offline half of Datadog conformance: every catalog alert renders to monitors, except where a scenario uses a
  * feature Datadog can't express. A live `AlertBackend` running the scenarios against Datadog comes later.
  */
class DatadogRenderConformanceSuite extends munit.FunSuite:
  /** Features Datadog can't render, with the reason. */
  def gap(f: Feature): Option[String] = f match
    case Feature.Quantile(q) if !DatadogQuery.Percentiles.contains(q) => Some(s"no p${q * 100} for distributions")
    case Feature.MixedTimeAggregation                                 => Some("a monitor has one time aggregation")
    case _                                                            => None

  private val renderer = DatadogMonitorRenderer()

  Catalog.all.filter(_.alerts.nonEmpty).foreach { s =>
    val gaps = s.features.toList.flatMap(gap)
    test(s"${s.id}: ${if gaps.isEmpty then "renders" else s"is rejected (${gaps.mkString("; ")})"}") {
      val result = renderer.render(s.id, s.alerts)
      if gaps.isEmpty then
        val rendered = result.fold(es => fail(es.mkString("\n")), identity)
        assertEquals(rendered.map(_.alertId), s.alerts.map(_.id))
        rendered.foreach(a => assert(DatadogMonitorRenderer.toJson(a.signal).contains(s"alert_id:${a.alertId}")))
      else assert(result.isLeft, result)
    }
  }
