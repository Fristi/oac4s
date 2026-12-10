# Example walkthrough

The repo's `example/` is a complete setup: an http4s server emits a few metrics and calls open-meteo.com through an
instrumented connection pool. Alerts and dashboards are defined over the same metric definitions, rendered into a
committed lock dir and applied to a local Grafana.

| Module              | Directory            | What                                                                       |
|---------------------|----------------------|----------------------------------------------------------------------------|
| `exampleMetrics`    | `example/metrics`    | metric definitions shared by the server (emits) and monitoring (alerts, dashboards) |
| `exampleServer`     | `example/server`     | http4s server exporting the example, JVM, Cats Effect and keypool metrics over OTLP |
| `exampleMonitoring` | `example/monitoring` | `ExampleAlerts`, `ExampleDashboard`, the three blocks, and `generate` for the lock dir |
| `examplePulumi`     | `example/pulumi`     | the same resources with Pulumi, see [Pulumi (Besom)](/provisioning/pulumi)  |

## The metrics

`example/metrics/src/main/scala/oac4s/example/metrics/Metrics.scala` defines four metrics, with typed values from
squants (see [Typed values](/metrics/typed-values)):

| Object                 | Metric                         | Instrument      | Value                     | Labels                |
|------------------------|--------------------------------|-----------------|---------------------------|-----------------------|
| `HttpRequestDuration`  | `http.server.request.duration` | histogram       | `Time`, recorded in `s`   | `route`, `status`     |
| `GeneratorPower`       | `generator.power`              | histogram       | `Power`, recorded in `kW` | `generator`           |
| `GeneratorTemperature` | `generator.temperature`        | gauge           | `Temperature`, in `Cel`   | `generator`           |
| `UnprocessedMails`     | `mail.unprocessed`             | up-down counter | `Long`                    | `mailbox`             |

The labels are enums: `Route` (`/generator`, `/mails`, `/mails/process`, `/weather`), `Status` (`ok`, `error`),
`Generator` (`north`, `south`) and `Mailbox` (`inbox`, `support`). The histogram buckets are typed too:

```scala
object HttpRequestDuration
    extends HistogramDef[Time](
      "http.server.request.duration",
      Buckets.unsafeFrom(SquantsKinds.double(Seconds, "s"))(Milliseconds(5), Milliseconds(25), Milliseconds(100), Milliseconds(250), Milliseconds(500), Seconds(1), Seconds(2)),
      Some("Duration of HTTP server requests")
    ):
  val route  = label[Route]("route")
  val status = label[Status]("status")
```

```scala mdoc
import oac4s.example.metrics.*

HttpRequestDuration.labels.map(_.key)
GeneratorPower.name
```

## The server

`example/server/src/main/scala/oac4s/example/server/Main.scala` is an `IOApp.Simple`. It sets up three kinds of
instrumentation on one autoconfigured `OtelJava`, each kept open for the app's lifetime:

```scala
OtelJava.autoConfigured[IO]()
  .flatTap(otel => Resource.fromAutoCloseable(IO(RuntimeTelemetry.create(otel.underlying))))
  .flatTap(otel => IORuntimeMetrics.register[IO](runtime.metrics, IORuntimeMetrics.Config.default)(using summon, otel.meterProvider))
  .flatMap(otel => OpenMeteo.resource(using otel.meterProvider).tupleLeft(otel))
```

- runtime-telemetry exports the JVM metrics of the [JVM block](/blocks/jvm)
- `IORuntimeMetrics` exports the metrics of the [Cats Effect block](/blocks/cats-effect)
- the open-meteo client pool exports the metrics of the [keypool block](/blocks/keypool)

The example metrics go through the [otel4s backend](/metrics/otel4s). A definition that fails validation stops the
app with its error:

```scala
hists    = Otel4sHistogramAlgebra[IO](meter)
gauges   = Otel4sGaugeAlgebra[IO](meter)
updowns  = Otel4sUpDownCounterAlgebra[IO](meter)
latency <- orFail(hists.histogram(HttpRequestDuration))
power   <- orFail(hists.histogram(GeneratorPower))
temp    <- orFail(gauges.gauge(GeneratorTemperature))
mails   <- orFail(updowns.upDownCounter(UnprocessedMails))
```

| Endpoint             | Does                                                                                       |
|----------------------|--------------------------------------------------------------------------------------------|
| `GET /generator`     | records a random power reading of 0 to 120 kW for a random generator, and a temperature of `20 + 0.7 * kW` °C |
| `GET /mails`         | adds 0 to 5 unprocessed mails to a random mailbox                                          |
| `GET /mails/process` | processes 0 to 5 of the unprocessed mails of a random mailbox                              |
| `GET /weather`       | fetches the current weather of six cities in parallel from open-meteo.com                  |

Every endpoint sleeps a random 5 to 300 ms first and is timed into `HttpRequestDuration`, by route and status;
failures become a 500 with status `error`:

```scala
timed = (route: Route) => (handle: IO[Response[IO]]) =>
  for
    start  <- IO.monotonic
    jitter <- random.betweenInt(5, 300)
    res    <- (IO.sleep(jitter.millis) *> handle).handleErrorWith(e => InternalServerError(e.getMessage))
    end    <- IO.monotonic
    status  = if res.status.isSuccess then Status.Ok else Status.Error
    _      <- hists.record(latency, Nanoseconds((end - start).toNanos), HttpRequestDuration.route := route, HttpRequestDuration.status := status)
  yield res
```

The latency is recorded as `Nanoseconds` and converted to seconds by the histogram's kind.

### A keypool of ember clients

`example/server/src/main/scala/oac4s/example/server/OpenMeteo.scala` needs a pool that exports keypool metrics.
Ember builds its own connection pool internally and gives no access to its metrics, so each pooled resource is an
ember client limited to one connection: borrowing a client is borrowing a connection.

```scala
def resource(using MeterProvider[IO]): Resource[IO, OpenMeteo] =
  val metrics = Otel4sMetrics.provider[IO](Otel4sMetrics.Config.default.addConstAttributes(Attribute("pool.name", "open-meteo")))
  KeyPool
    .Builder[IO, Uri.Authority, Client[IO]]((_: Uri.Authority) =>
      EmberClientBuilder.default[IO].withMaxTotal(1).withMaxPerKey(_ => 1).withTimeout(10.seconds).build
    )
    .withMaxPerKey(_ => 4)
    .withMaxTotal(4) // limits concurrent borrows; maxPerKey only caps the idle clients kept per key
    .withIdleTimeAllowedInPool(30.seconds)
    .withMetricsProvider(metrics)
    .build
```

- `pool.name="open-meteo"` is a constant attribute, since keypool doesn't set it.
- The pool holds 4 clients for the 6 parallel requests of `/weather`, so some requests wait for a client: pending
  acquires and acquire time on the keypool dashboard.
- A failed request marks its client `Reusable.DontReuse`, as it may hold a broken connection. These show up as
  `not_reusable` destroys.
- Ember connects lazily, so `keypool.resource.create.duration` measures creating the client, not the TCP and TLS
  handshake.

The server's OTLP setup comes from `run / envVars` in `build.sbt`: `OTEL_SERVICE_NAME=example-server` (the `job`
label), `OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4318` over `http/protobuf`, a 5 s metric export interval, and
traces and logs off.

## The monitoring

### Alerts

`example/monitoring/src/main/scala/oac4s/example/monitoring/ExampleAlerts.scala`:

| Alert                     | Kind      | Signal                                         | Warning   | Critical | Notes                              |
|---------------------------|-----------|------------------------------------------------|-----------|----------|------------------------------------|
| `http-p99-<route>`        | `Measure` | p99 `HttpRequestDuration` of one route, 5m     | 250 ms    | 1 s      | one per `Route`, `minEvents = 10`  |
| `http-max-latency`        | `Measure` | slowest request per route, 30m                 | 500 ms    | 1 s      | `groupBy` route, resolves on missing data |
| `generator-power-p95`     | `Measure` | p95 `GeneratorPower`, 5m                       | 100 kW    | 110 kW   | `minEvents = 10`                   |
| `generator-overheating`   | `Level`   | max `GeneratorTemperature` over 5m             | 80 °C     | 95 °C    | `groupBy` generator                |
| `mail-unprocessed`        | `Level`   | last `UnprocessedMails`, 5m                    | 50        | 200      | `groupBy` mailbox                  |

Thresholds are typed: `Milliseconds(250)`, `Kilowatts(100)`, `Celsius(80)`. They are converted to the metric's
recorded unit:

```scala mdoc
import oac4s.example.monitoring.*

ExampleAlerts.all.map(a => a.id -> a.thresholds)
```

`http-max-latency` mirrors Datadog's `max(last_30m):max:... by {route} > 1`. On a histogram the max thresholds must be
bucket bounds: "the max is above 500 ms" is exactly "some request took longer than 500 ms". See
[Signals](/alerts/signals) and [Grouping and missing data](/alerts/grouping-missing-data).

### Dashboard

`ExampleDashboard.dashboard` (uid `oac4s-example`) has three rows:

- **HTTP**: requests/s, requests/s by route and status, p99 latency by route with the `http-p99-generator` thresholds,
  a latency heatmap
- **Generators**: the `generator-power-p95` alert widget, median power by generator, temperature with a 95 °C
  threshold line, the `generator-overheating` alert widget, a power heatmap
- **Mail**: unprocessed mails by mailbox and the `mail-unprocessed` alert widget

```scala mdoc
ExampleDashboard.dashboard.rows.map(r => r.title -> r.widgets.size)
```

See [Dashboards](/dashboards/dashboards) for the widgets.

### Generate

`Generate.scala` puts everything into one manifest: the example folder, plus one folder per block with its default
alerts and its dashboard showing them. Example rules are evaluated every 10 s, block rules every minute.

| Folder uid                  | Title                     | Dashboard       | Rule group    |
|-----------------------------|---------------------------|-----------------|---------------|
| `oac4s-example`             | oac4s example             | `oac4s-example` | `example`     |
| `oac4s-example-jvm`         | oac4s example JVM         | `jvm`           | `jvm`         |
| `oac4s-example-keypool`     | oac4s example keypool     | `keypool`       | `keypool`     |
| `oac4s-example-cats-effect` | oac4s example Cats Effect | `cats-effect`   | `cats-effect` |

```scala mdoc
import oac4s.grafana.provisioner.LockDir

LockDir.render(ExampleGrafana.manifest).keys.toList.sorted
```

`sbt grafanaGenerate` writes these into `example/grafana/generated/`, and `GeneratedFilesSuite` fails `sbt test`
while they are stale. See [Lock dir and provisioner](/provisioning/lock-dir).

## Run it

`example/docker-compose.yml` runs `grafana/otel-lgtm:0.40.0`: Grafana, Prometheus and an OTel collector in one
container, with Grafana on port 3000, OTLP gRPC on 4317 and OTLP HTTP on 4318, and the admin login pinned to
`admin` / `admin`. Alerts and dashboards are not mounted: they are applied over Grafana's HTTP API, the same way CI
would against a production Grafana.

```sh
cd example && docker compose up -d && cd ..   # Grafana on :3000, OTLP on :4318
sbt grafanaApply                              # folders, dashboards, rule groups into Grafana
sbt exampleServer/run                         # http://localhost:8080
```

Then generate traffic:

```sh
while true; do curl -s localhost:8080/generator; curl -s localhost:8080/mails; curl -s localhost:8080/mails/process; curl -s localhost:8080/weather; echo; sleep 0.2; done
```

Open `http://localhost:3000`. Folder *oac4s example* has the example dashboard and alerts; *oac4s example JVM*,
*oac4s example keypool* and *oac4s example Cats Effect* those of the blocks.

## Which alerts fire, and why

With the loop running, after a minute or two:

- **`http-p99-*` warnings.** Every request sleeps up to 300 ms, so the p99 lands in the 250 to 500 ms bucket: above
  the 250 ms warning, below the 1 s critical. `/weather` adds the open-meteo round trips on top.
- **`generator-power-p95` warning.** Power is uniform over 0 to 120 kW, so the p95 (114 kW) falls in the bucket above
  110 kW, the highest bound. Prometheus reports such a quantile as that bound, 110 kW: above the 100 kW warning, but
  not above the 110 kW critical.
- **`generator-overheating`.** The temperature reaches up to 104 °C (`20 + 0.7 * 120`), so the 5 minute maximum is
  soon above the 80 °C warning and, usually, the 95 °C critical.
- **`http-max-latency`** fires for any route with a request above 500 ms in the last 30 minutes, typically
  `/weather`.
- **`mail-unprocessed`** depends on the loop. `/mails` and `/mails/process` both move 0 to 5 mails of a random
  mailbox, so with both in the loop the backlog only drifts. Drop `curl -s localhost:8080/mails/process;` from the
  loop to see it grow past 50 per mailbox and fire; put it back and the backlog stops growing.
- **`keypool-acquire-latency`** may warn: two of the six `/weather` requests wait for a client for the length of an
  open-meteo request, which pushes the p99 acquire time towards the 0.1 s warning.

The JVM and Cats Effect alerts stay quiet on a healthy laptop: they guard against full heaps, GC overhead, CPU and
starvation, which this load doesn't cause.

## Provision with Pulumi instead

`example/pulumi` provisions the same folders, dashboards and rule groups as Pulumi resources, and can route alerts to
Telegram. See [Pulumi (Besom)](/provisioning/pulumi).
