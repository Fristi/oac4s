package oac4s.alerts.grafana

import com.grafana.foundation.cog.Builder
import com.grafana.foundation.cog.variants.Dataquery
import com.grafana.foundation.prometheus.DataqueryBuilder
import oac4s.alerts.Alert

/** Data sources live in the `grafana` module, shared with dashboards. */
export oac4s.grafana.GrafanaDatasource

/** Compiles an alert's rules into the query language and query model of data source `D`. */
trait SignalQuery[D <: GrafanaDatasource]:
  /** The query of the alert's rule at `threshold`, and the value its result is compared with. */
  def rule(alert: Alert, threshold: Double): PromQLSignal.RuleQuery

  /** A query returning one series per group without data. */
  def missing(alert: Alert): String

  def model(datasource: D, expr: String, refId: String): Builder[Dataquery]

object SignalQuery:
  given SignalQuery[GrafanaDatasource.Prometheus] with
    def rule(alert: Alert, threshold: Double): PromQLSignal.RuleQuery = PromQLSignal.query(alert, threshold)
    def missing(alert: Alert): String                                 = PromQLSignal.missing(alert)

    def model(datasource: GrafanaDatasource.Prometheus, expr: String, refId: String): Builder[Dataquery] =
      DataqueryBuilder()
        .datasource(datasource.ref)
        .expr(expr)
        .instant()
        .refId(refId)
