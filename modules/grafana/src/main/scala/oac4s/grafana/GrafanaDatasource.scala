package oac4s.grafana

import com.grafana.foundation.common.DataSourceRef

/** A Grafana data source that alerts and dashboards query. The case fixes the query language signals are compiled
  * to: `Prometheus` means PromQL. Renderers only accept data sources they have a query instance for.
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
