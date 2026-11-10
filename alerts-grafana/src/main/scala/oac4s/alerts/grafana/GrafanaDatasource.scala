package oac4s.alerts.grafana

import com.grafana.foundation.cog.Builder
import com.grafana.foundation.cog.variants.Dataquery
import com.grafana.foundation.common.DataSourceRef
import com.grafana.foundation.prometheus.DataqueryBuilder
import oac4s.alerts.Alert

/** A Grafana data source that alerts query. The case fixes the query language the alert signal is compiled to:
  * `Prometheus` means PromQL. Only data sources with a [[SignalQuery]] instance can be used to render alerts.
  */
sealed trait GrafanaDatasource:
  def uid: String
  /** Grafana plugin id, e.g. `prometheus`. */
  def pluginType: String
  def ref: DataSourceRef = DataSourceRef(pluginType, uid)

object GrafanaDatasource:
  /** A Prometheus-compatible data source (Prometheus, Mimir, Grafana Cloud Metrics); queried with PromQL. */
  final case class Prometheus(uid: String) extends GrafanaDatasource:
    def pluginType: String = "prometheus"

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
