package oac4s.dashboards

import _root_.squants.time.{Milliseconds, Seconds, Time}
import oac4s.{Buckets, CounterDef, GaugeDef, HistogramDef, LabelCodec, LabelKey, StringValued, ValueKind}
import oac4s.alerts.*
import oac4s.filter.*
import oac4s.squants.SquantsKinds
import scala.concurrent.duration.*

enum Env(val labelValue: String) extends StringValued derives LabelCodec:
  case Prod    extends Env("prod")
  case Staging extends Env("staging")

enum Tenant derives LabelCodec:
  case Acme, Globex

enum Route derives LabelCodec:
  case Home, Checkout

enum Outcome(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok     extends Outcome("ok")
  case Failed extends Outcome("failed")

/** Shared, contextual dimensions: set in middleware with `LabelScope.scoped`, filtered on with variables. */
val EnvKey    = LabelKey[Env]("env")
val TenantKey = LabelKey[Tenant]("tenant")

object Requests extends CounterDef[Long]("http.requests", ValueKind.LongKind):
  val route   = label[Route]("route")
  val outcome = label[Outcome]("outcome")
  val env     = label(EnvKey)
  val tenant  = label(TenantKey)

/** Open connections, a gauge scoped by the dashboard variables. */
object Connections extends GaugeDef[Long]("http.connections", ValueKind.LongKind, unit = Some("{connection}")):
  val route  = label[Route]("route")
  val env    = label(EnvKey)
  val tenant = label(TenantKey)

/** Latency in squants `Time`, recorded in seconds. */
object Latency
    extends HistogramDef[Time](
      "http.duration",
      Buckets.unsafeFrom(SquantsKinds.double(Seconds, "s"))(Milliseconds(100), Milliseconds(300), Seconds(1))
    ):
  val route = label[Route]("route")
  val env   = label(EnvKey)
  val tenant = label(TenantKey)

/** A metric without the tenant dimension. */
object Jobs extends CounterDef[Long]("jobs.run", ValueKind.LongKind):
  val env = label(EnvKey)

object FailureRate:
  val alert: Alert = Alert.Ratio.unsafeFrom(
    id = "http-failure-rate",
    description = "HTTP failure rate",
    signal = Signal.ratio(Requests)(base = Filter.All(), subset = Requests.outcome === Outcome.Failed),
    window = 15.minutes,
    warning = Some(Percent(2)),
    critical = Percent(5)
  )
