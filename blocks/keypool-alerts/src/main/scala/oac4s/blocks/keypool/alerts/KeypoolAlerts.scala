package oac4s.blocks.keypool.alerts

import oac4s.{Label, LabelKey, MetricDef}
import oac4s.alerts.*
import oac4s.blocks.keypool.metrics.*
import oac4s.filter.*
import scala.concurrent.duration.*

/** When one keypool alert fires: thresholds in the alert's own scale (see [[KeypoolAlertsConfig]]), evaluated over
  * `window`, firing once the threshold has been crossed for `pendingFor`.
  */
final case class AlertSettings(
    critical: Double,
    warning: Option[Double] = None,
    window: FiniteDuration = 5.minutes,
    pendingFor: Option[FiniteDuration] = Some(5.minutes)
)

/** Configures [[KeypoolAlerts]]. The defaults work out of the box; `None` disables an alert.
  *
  * @param idPrefix       alert ids are `<idPrefix>-<alert>`, e.g. `keypool-acquire-latency`
  * @param groupBy        one alert instance per combination; every keypool metric declares `pool.name`, `job` and
  *                       `instance`
  * @param labels         added to every alert, e.g. a team or routing label
  * @param acquireLatency p99 seconds to obtain a resource from the pool: requests queue for a full pool or wait on
  *                       resource creation
  * @param pending        average number of requests waiting for a resource: the pool is too small for the load
  * @param createLatency  p99 seconds to create a resource, e.g. a slow connect or TLS handshake
  * @param notReusable    resources per second destroyed because their user marked them not reusable, usually after
  *                       failures; off by default, as the normal rate depends on the application
  */
final case class KeypoolAlertsConfig(
    idPrefix: String = "keypool",
    groupBy: List[LabelKey[?]] = List(KeypoolAttributes.PoolName, KeypoolAttributes.Job, KeypoolAttributes.Instance),
    labels: Map[String, String] = Map.empty,
    acquireLatency: Option[AlertSettings] = Some(AlertSettings(critical = 0.5, warning = Some(0.1))),
    pending: Option[AlertSettings] = Some(AlertSettings(critical = 10, warning = Some(1))),
    createLatency: Option[AlertSettings] = Some(AlertSettings(critical = 5, warning = Some(1))),
    notReusable: Option[AlertSettings] = None
)

/** Alerts on the connection pool metrics of keypool's otel4s module ([[oac4s.blocks.keypool.metrics]]). Disabled
  * alerts are `None`.
  */
final case class KeypoolAlerts private (
    acquireLatency: Option[Alert],
    pending: Option[Alert],
    createLatency: Option[Alert],
    notReusable: Option[Alert]
):
  def all: List[Alert] = List(acquireLatency, pending, createLatency, notReusable).flatten

object KeypoolAlerts:
  def from(config: KeypoolAlertsConfig = KeypoolAlertsConfig()): Either[String, KeypoolAlerts] =
    def id(name: String) = s"${config.idPrefix}-$name"

    val acquireLatency = config.acquireLatency.map { s =>
      grouped(KeypoolAcquireDuration, config)(groupBy =>
        Alert.Measure.from(
          id = id("acquire-latency"),
          description = "keypool p99 time to acquire a resource (s)",
          signal = Signal.quantile(KeypoolAcquireDuration)(0.99, Filter.All()),
          window = s.window,
          critical = s.critical,
          warning = s.warning,
          pendingFor = s.pendingFor,
          labels = config.labels,
          groupBy = groupBy
        )
      )
    }

    val pending = config.pending.map { s =>
      grouped(KeypoolAcquirePending, config)(groupBy =>
        Alert.Level.from(
          id = id("pending"),
          description = "keypool requests waiting for a resource",
          signal = Signal.avgOverTime(KeypoolAcquirePending)(Filter.All()),
          window = s.window,
          critical = s.critical.round,
          warning = s.warning.map(_.round),
          pendingFor = s.pendingFor,
          labels = config.labels,
          groupBy = groupBy
        )
      )
    }

    val createLatency = config.createLatency.map { s =>
      grouped(KeypoolResourceCreateDuration, config)(groupBy =>
        Alert.Measure.from(
          id = id("create-latency"),
          description = "keypool p99 time to create a resource (s)",
          signal = Signal.quantile(KeypoolResourceCreateDuration)(0.99, Filter.All()),
          window = s.window,
          critical = s.critical,
          warning = s.warning,
          pendingFor = s.pendingFor,
          labels = config.labels,
          groupBy = groupBy
        )
      )
    }

    val notReusable = config.notReusable.map { s =>
      Alert.Expr.from(
        id = id("not-reusable"),
        description = "keypool resources destroyed as not reusable (per second)",
        signal = Signal.perSecond(
          Signal.count(KeypoolResourceDestroyed)(KeypoolResourceDestroyed.destroyReason === KeypoolDestroyReason.NotReusable)
        ),
        window = s.window,
        critical = s.critical,
        warning = s.warning,
        pendingFor = s.pendingFor,
        labels = config.labels,
        groupBy = config.groupBy
      )
    }

    val all    = List(acquireLatency, pending, createLatency, notReusable)
    val errors = all.flatten.collect { case Left(e) => e }
    def get(a: Option[Either[String, Alert]]) = a.flatMap(_.toOption)
    Either.cond(
      errors.isEmpty,
      new KeypoolAlerts(get(acquireLatency), get(pending), get(createLatency), get(notReusable)),
      errors.mkString("; ")
    )

  /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
  def unsafeFrom(config: KeypoolAlertsConfig = KeypoolAlertsConfig()): KeypoolAlerts =
    from(config).fold(e => throw IllegalArgumentException(e), identity)

  /** Single-metric alerts group by labels of their metric: the metric's labels for the configured shared keys. */
  private def grouped(metric: MetricDef[?], config: KeypoolAlertsConfig)(
      alert: List[Label[?, ?]] => Either[String, Alert]
  ): Either[String, Alert] =
    val labels  = config.groupBy.map(k => k -> metric.labels.find(_.shared.exists(_ eq k)))
    val missing = labels.collect { case (k, None) => k.key }
    if missing.nonEmpty then Left(s"${metric.name} has no label for groupBy ${missing.mkString(", ")}")
    else alert(labels.flatMap(_._2))

object AlertSettings:
  /** The not-reusable alert's settings when enabled: warning at 1, critical at 5 destroyed resources per second. */
  val NotReusable: AlertSettings = AlertSettings(critical = 5, warning = Some(1))
