package oac4s.alerts.grafana

import com.grafana.foundation.cog.Builder
import com.grafana.foundation.cog.variants.Dataquery
import com.grafana.foundation.prometheus.DataqueryBuilder
import oac4s.alerts.Alert

/** Data sources live in the `grafana` module, shared with dashboards. */
export oac4s.grafana.GrafanaDatasource

/** Compiles an alert's signal into the query model of data source `D`. */
trait SignalQuery[D <: GrafanaDatasource]:
  def model(datasource: D, alert: Alert, refId: String): Builder[Dataquery]

object SignalQuery:
  given SignalQuery[GrafanaDatasource.Prometheus] with
    def model(datasource: GrafanaDatasource.Prometheus, alert: Alert, refId: String): Builder[Dataquery] =
      DataqueryBuilder()
        .datasource(datasource.ref)
        .expr(PromQLSignal.query(alert))
        .instant()
        .refId(refId)
