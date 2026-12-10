# Getting Started

This page takes one metric from definition to a tested, rendered alert. A full runnable application is described in
the [example walkthrough](/example/walkthrough).

Add the modules you need. Organization is `oac4s`, artifacts are the sbt project ids in lowercase:

```scala
libraryDependencies ++= Seq(
  "oac4s" %% "core"          % "@VERSION@",  // metric definitions
  "oac4s" %% "otel4s"        % "@VERSION@",  // emit over OTLP
  "oac4s" %% "alerts"        % "@VERSION@",  // alert model
  "oac4s" %% "alertsgrafana" % "@VERSION@",  // render Grafana alert rules
  "oac4s" %% "alertstestkit" % "@VERSION@" % Test
)
```

## 1. Define the metric

Label values come from closed enums that derive `LabelCodec`. By default the value is the case name; extend
`StringValued` to choose it yourself. Labels are declared inside the metric's object, so they belong to that metric.

```scala mdoc:silent
import oac4s.*

enum Handler derives LabelCodec:
  case InvoiceEventHandler, RefundEventHandler

enum Outcome(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok     extends Outcome("ok")
  case Failed extends Outcome("failed")

object WebhookHandlerResult
    extends CounterDef[Long]("billing_service.webhook_handler_result", ValueKind.LongKind):
  val handler = label[Handler]("handler")
  val outcome = label[Outcome]("outcome")
```

Both labels are closed, so the number of series has a known upper bound. Each label is absent or one of its values,
so that is (2 + 1) × (2 + 1):

```scala mdoc
WebhookHandlerResult.maxSeries
```

## 2. Emit it

Any `CounterAlgebra[F]` creates the instrument and records values. `unsafeCounter` throws on an invalid definition
(for example duplicate label keys); `counter` returns `Either[String, F[...]]` instead.

```scala mdoc:compile-only
import cats.effect.IO

def handleInvoice(alg: CounterAlgebra[IO]): IO[Unit] =
  for
    ctr <- alg.unsafeCounter(WebhookHandlerResult)
    _   <- alg.inc(ctr, WebhookHandlerResult.handler := Handler.InvoiceEventHandler,
                        WebhookHandlerResult.outcome := Outcome.Ok)
  yield ()
```

In production the algebra is `Otel4sCounterAlgebra`, see [otel4s backend](/metrics/otel4s). A label of another
metric does not compile:

```scala mdoc:silent
object OtherMetric extends CounterDef[Long]("other", ValueKind.LongKind):
  val handler = label[Handler]("handler")
```

```scala mdoc:fail
def wrong(alg: CounterAlgebra[cats.effect.IO]) =
  alg.unsafeCounter(WebhookHandlerResult).flatMap(ctr => alg.inc(ctr, OtherMetric.handler := Handler.InvoiceEventHandler))
```

## 3. Alert on it

The alert refers to the same definition and its labels. Ratio thresholds are `Percent` values.

```scala mdoc:silent
import oac4s.alerts.*
import oac4s.filter.*
import scala.concurrent.duration.*

val failureRate = Alert.Ratio.unsafeFrom(
  id          = "invoice-webhook-failure-rate",
  description = "Invoice webhook failure rate",
  signal      = Signal.ratio(WebhookHandlerResult)(
                  base   = WebhookHandlerResult.handler === Handler.InvoiceEventHandler,
                  subset = WebhookHandlerResult.outcome === Outcome.Failed),
  window      = 15.minutes,
  warning     = Some(Percent(2)),
  critical    = Percent(5),
  minEvents   = Some(20)            // ignore low-traffic windows
)
```

`Alert.Ratio.from` takes the same arguments and returns `Either[String, Alert.Ratio]`. See
[Defining alerts](/alerts/defining-alerts) for all alert types.

## 4. Test it

The testkit records into memory and evaluates alerts on a manual clock:

```scala mdoc:silent
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import oac4s.alerts.testkit.*

val firing =
  for
    rt  <- TestAlertRuntime.manual[IO](List(failureRate))
    alg  = TestCounterAlgebra[IO](rt.recorder)
    ctr <- alg.unsafeCounter(WebhookHandlerResult)
    _   <- alg.add(ctr, 70L, WebhookHandlerResult.handler := Handler.InvoiceEventHandler,
                             WebhookHandlerResult.outcome := Outcome.Ok)
    _   <- alg.add(ctr, 30L, WebhookHandlerResult.handler := Handler.InvoiceEventHandler,
                             WebhookHandlerResult.outcome := Outcome.Failed)
    _   <- rt.advance(1.minute)
    f   <- rt.firing
  yield f
```

```scala mdoc
firing.unsafeRunSync()
```

30% failures is above both thresholds. Put this in a munit suite, see [Testkit](/testing/testkit).

## 5. Render it

Render the alert as a Grafana rule group against a Prometheus data source:

```scala mdoc:silent
import oac4s.alerts.grafana.*
import oac4s.grafana.GrafanaDatasource

val renderer = GrafanaAlertRenderer.unsafeFrom(GrafanaDatasource.Prometheus(uid = "prom"), folderUid = "billing")
val json     = renderer.renderJson("billing", List(failureRate))
```

```scala mdoc
println(json.linesIterator.take(25).mkString("\n"))
```

The JSON is the body for Grafana's `PUT /api/v1/provisioning/folder/{uid}/rule-groups/{group}`. Commit it to a
[lock dir](/provisioning/lock-dir) and apply it, or render Datadog monitors instead
([Datadog monitors](/backends/datadog-monitors)).

## Next steps

- Add [histograms](/metrics/histograms) and latency alerts.
- Build a [dashboard](/dashboards/dashboards) from the same definitions.
- Add the [JVM, keypool and Cats Effect blocks](/blocks/overview).
