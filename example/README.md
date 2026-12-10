# oac4s example

An http4s server emits a few metrics and calls open-meteo.com through an instrumented connection pool. Alerts and
dashboards are defined over the same metric definitions and applied to Grafana over its HTTP API.

| Module              | What                                                                                     |
|---------------------|------------------------------------------------------------------------------------------|
| `exampleMetrics`    | `HttpRequestDuration`, `GeneratorPower`, `GeneratorTemperature`, `UnprocessedMails`      |
| `exampleServer`     | http4s server emitting them over OTLP, plus JVM, Cats Effect and keypool runtime metrics |
| `exampleMonitoring` | `ExampleAlerts`, `ExampleDashboard` and the blocks; `sbt grafanaGenerate` renders them into `grafana/generated/` |
| `examplePulumi`     | The same resources provisioned with Pulumi through Besom, see [`pulumi/`](pulumi/README.md) |

## Run

```sh
cd example && docker compose up -d && cd ..   # Grafana on :3000 (admin/admin), OTLP on :4318
sbt grafanaApply                              # folders, dashboards, rule groups into Grafana
sbt exampleServer/run                         # http://localhost:8080
while true; do curl -s localhost:8080/generator; curl -s localhost:8080/mails; curl -s localhost:8080/weather; echo; sleep 0.2; done
```

Open http://localhost:3000 and browse the *oac4s example* folders. With this loop the latency, generator and
unprocessed mails alerts fire after a minute or two; add `curl -s localhost:8080/mails/process;` and the mail backlog
stops growing.

## Workflow

`grafana/generated/` is a committed lock dir: change `ExampleAlerts` / `ExampleDashboard`, run `sbt grafanaGenerate`
and commit the diff (`GeneratedFilesSuite` fails `sbt test` while it is stale), `sbt grafanaPlan` to preview and
`sbt grafanaApply` to apply.

## Documentation

- [Example walkthrough](../docs-src/example/walkthrough.md): every module, endpoint and alert, and why it fires
- [Lock dir and provisioner](../docs-src/provisioning/lock-dir.md): flags, credentials, overwrite semantics, CI
- [Pulumi (Besom)](../docs-src/provisioning/pulumi.md)
