# otel4s backend

The `otel4s` module implements the four metric algebras on [otel4s](https://github.com/typelevel/otel4s), so
metric definitions are exported over OTLP to any OpenTelemetry-compatible backend (an OpenTelemetry Collector,
Grafana's LGTM stack, Datadog).

```scala
libraryDependencies += "oac4s" %% "otel4s" % "@VERSION@"
```

The module only depends on `otel4s-core-metrics`. Pick an otel4s implementation and an exporter yourself; the
example app uses these (versions from its build):

```scala
libraryDependencies ++= Seq(
  "org.typelevel"   %% "otel4s-oteljava"                           % "1.2.0",
  "io.opentelemetry" % "opentelemetry-exporter-otlp"               % "1.68.0",
  "io.opentelemetry" % "opentelemetry-sdk-extension-autoconfigure" % "1.68.0"
)
```

## 1. One algebra per instrument type

Each algebra takes a `Meter[F]` and needs a `Functor[F]`:

| Algebra | otel4s instrument |
|---------|-------------------|
| `Otel4sCounterAlgebra[F](meter)` | `Counter` |
| `Otel4sHistogramAlgebra[F](meter)` | `Histogram`, with the definition's explicit bucket boundaries |
| `Otel4sGaugeAlgebra[F](meter)` | synchronous `Gauge` |
| `Otel4sUpDownCounterAlgebra[F](meter)` | `UpDownCounter` |

When creating an instrument, each one uses the definition's:

- `name` as the instrument name,
- `description`, if set,
- `effectiveUnit` (the explicit `unit`, or the one carried by the kind), if any,
- kind, to pick `Long` or `Double` and convert typed values (see [Typed values](/metrics/typed-values)).

Labels become attributes with the label's key and encoded value.

```scala mdoc:silent
import cats.effect.IO
import oac4s.*
import oac4s.otel4s.*
import org.typelevel.otel4s.metrics.Meter

enum Route derives LabelCodec:
  case Home, Checkout

object Requests extends CounterDef[Long]("http.requests", ValueKind.LongKind, Some("Requests")):
  val route = label[Route]("route")

object Latency
    extends HistogramDef[Double]("http.server.duration", Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("s"))(0.05, 0.1, 0.3, 1.0)):
  val route = label[Route]("route")

object InFlight extends UpDownCounterDef[Long]("http.server.active_requests", ValueKind.LongKind):
  val route = label[Route]("route")
```

```scala mdoc:compile-only
def program(meter: Meter[IO]): IO[Unit] =
  val counters   = Otel4sCounterAlgebra[IO](meter)
  val histograms = Otel4sHistogramAlgebra[IO](meter)
  val updowns    = Otel4sUpDownCounterAlgebra[IO](meter)
  for
    requests <- counters.unsafeCounter(Requests)
    latency  <- histograms.unsafeHistogram(Latency)
    inFlight <- updowns.unsafeUpDownCounter(InFlight)
    _        <- updowns.inc(inFlight, InFlight.route := Route.Home)
    _        <- counters.inc(requests, Requests.route := Route.Home)
    _        <- histograms.record(latency, 0.12, Latency.route := Route.Home)
    _        <- updowns.dec(inFlight, InFlight.route := Route.Home)
  yield ()
```

Instruments are nominal in their metric (`Otel4sCounter[F, M, A]`, `Otel4sHistogram[F, M, A]`, ...), so labels of
other metrics are rejected at compile time. Each exposes the otel4s instrument as `underlying`.

## 2. Wiring a `Meter`

With `otel4s-oteljava`, `OtelJava.autoConfigured` builds the OpenTelemetry SDK from `OTEL_*` environment variables
and system properties. This is the example server (`example/server/src/main/scala/oac4s/example/server/Main.scala`, see
the [walkthrough](/example/walkthrough)), trimmed to the metric setup. It isn't compiled here,
since the docs don't depend on `otel4s-oteljava`:

```scala
import oac4s.example.metrics.*
import oac4s.otel4s.{Otel4sGaugeAlgebra, Otel4sHistogramAlgebra, Otel4sUpDownCounterAlgebra}
import org.typelevel.otel4s.oteljava.OtelJava

object Main extends IOApp.Simple:
  /** Stops the app with the validation error of an invalid metric definition. */
  private def orFail[A](created: Either[String, IO[A]]): IO[A] =
    created.fold(e => IO.raiseError(IllegalArgumentException(e)), identity)

  def run: IO[Unit] =
    OtelJava.autoConfigured[IO]().use { otel =>
      for
        meter   <- otel.meterProvider.get("oac4s-example")
        hists    = Otel4sHistogramAlgebra[IO](meter)
        gauges   = Otel4sGaugeAlgebra[IO](meter)
        updowns  = Otel4sUpDownCounterAlgebra[IO](meter)
        latency <- orFail(hists.histogram(HttpRequestDuration))
        power   <- orFail(hists.histogram(GeneratorPower))
        temp    <- orFail(gauges.gauge(GeneratorTemperature))
        mails   <- orFail(updowns.upDownCounter(UnprocessedMails))
        // ... routes record with hists.record(latency, Nanoseconds(...), HttpRequestDuration.route := route, ...)
        //     and gauges.record(temp, Celsius(...), GeneratorTemperature.generator := gen)
      yield ()
    }
```

The definitions themselves live in a separate `example/metrics` module that only depends on `core` and `squants`,
so the monitoring project can build alerts and dashboards from them without otel4s. For example:

```scala mdoc:silent
import oac4s.example.metrics.{HttpRequestDuration, GeneratorTemperature}
```

```scala mdoc
HttpRequestDuration.bounds
HttpRequestDuration.effectiveUnit
GeneratorTemperature.effectiveUnit
```

The example uses `histogram(...)` / `gauge(...)` with `orFail`, so an invalid definition stops the app at startup
with its validation message instead of throwing. `unsafeHistogram` and friends are fine when the definitions are
known to be valid.

## 3. OTLP export settings

The OpenTelemetry SDK autoconfiguration reads standard environment variables. The example server's sbt build sets
these for `run`:

| Variable | Value | |
|----------|-------|---|
| `OTEL_SERVICE_NAME` | `example-server` | Resource `service.name` |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://localhost:4318` | OTLP receiver, e.g. a Collector or `grafana/otel-lgtm` |
| `OTEL_EXPORTER_OTLP_PROTOCOL` | `http/protobuf` | Port 4318 is OTLP over HTTP; use `grpc` with port 4317 |
| `OTEL_METRIC_EXPORT_INTERVAL` | `5000` | Export every 5 seconds (in milliseconds; the SDK default is 60000) |
| `OTEL_TRACES_EXPORTER` | `none` | Only metrics are exported |
| `OTEL_LOGS_EXPORTER` | `none` | |

```sh
export OTEL_SERVICE_NAME=my-service
export OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4318
export OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf
export OTEL_METRIC_EXPORT_INTERVAL=5000
export OTEL_TRACES_EXPORTER=none
export OTEL_LOGS_EXPORTER=none
```

In sbt, environment variables only apply to a forked `run`:

```scala
run / fork := true
run / envVars ++= Map(
  "OTEL_SERVICE_NAME"           -> "example-server",
  "OTEL_EXPORTER_OTLP_ENDPOINT" -> "http://localhost:4318",
  "OTEL_EXPORTER_OTLP_PROTOCOL" -> "http/protobuf",
  "OTEL_METRIC_EXPORT_INTERVAL" -> "5000",
  "OTEL_TRACES_EXPORTER"        -> "none",
  "OTEL_LOGS_EXPORTER"          -> "none"
)
```

## 4. Names on the backend

Prometheus (and so Grafana) stores OTLP metrics under translated names: `http.requests` becomes
`http_requests_total`, a histogram in `s` gets a `_seconds` suffix and `_bucket` / `_sum` / `_count` series. The
alert and dashboard renderers use the same translation (`oac4s.promql.PrometheusNaming`), so their queries match
what otel4s exports (see [Typed values](/metrics/typed-values#_2-units-and-prometheus-names)). Datadog keeps the
OTLP names and receives histograms as distributions (see [Datadog monitors](/backends/datadog-monitors)).

## 5. Contextual labels and tests

- Wrap any otel4s algebra with `withScope` to fill shared labels from the fiber scope (see
  [Contextual labels](/metrics/contextual-labels)).
- To assert on exported data, use otel4s' `MetricsTestkit` (`otel4s-oteljava-metrics-testkit`):

```scala
MetricsTestkit.inMemory[IO]().use { kit =>
  for
    meter  <- kit.meterProvider.get("test")
    alg     = Otel4sCounterAlgebra[IO](meter)
    c      <- alg.unsafeCounter(Requests)
    _      <- alg.add(c, 2L, Requests.route := Route.Home)
    points <- kit.collectMetrics
  yield assertEquals(points.find(_.getName == "http.requests").get.getDescription, "Requests")
}
```

- To test alerts without any exporter, record with the testkit algebras instead (see [Testkit](/testing/testkit)).
