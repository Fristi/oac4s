# oac4s example

An http4s server emits a few metrics and calls open-meteo.com through an instrumented connection pool. Alerts and
a dashboard are defined over the same metric definitions and applied to Grafana over its HTTP API.

| Module                | What                                                                                       |
|-----------------------|--------------------------------------------------------------------------------------------|
| `exampleMetrics`      | `HttpRequestDuration` (histogram, s), `GeneratorPower` (histogram, kW), `GeneratorTemperature` (gauge, Cel), `UnprocessedMails` (up-down counter) |
| `exampleServer`       | `GET /generator` records a random power reading and temperature, `GET /mails` adds unprocessed mails, `GET /mails/process` processes some; `GET /weather` fetches the current weather of six cities in parallel from open-meteo.com; all are timed into `HttpRequestDuration`. Also exports JVM runtime metrics (OpenTelemetry runtime-telemetry), Cats Effect runtime metrics (otel4s `IORuntimeMetrics`) and keypool metrics of the open-meteo client pool (keypool-otel4s) |
| `exampleMonitoring`   | `ExampleAlerts`, `ExampleDashboard`, plus the [JVM, keypool and Cats Effect blocks](../blocks/README.md) with their defaults; `sbt grafanaGenerate` renders them into `grafana/generated/` |

## Run

```sh
cd example && docker compose up -d && cd ..   # Grafana on :3000, OTLP on :4318
sbt grafanaApply                              # folder, dashboard, rule group into Grafana
sbt exampleServer/run                         # http://localhost:8080
while true; do curl -s localhost:8080/generator; curl -s localhost:8080/mails; curl -s localhost:8080/mails/process; curl -s localhost:8080/weather; echo; sleep 0.2; done
```

Open http://localhost:3000, folder *oac4s example*. Folder *oac4s example JVM* has the JVM dashboard and alerts for
the server, *oac4s example keypool* those of its open-meteo client pool, *oac4s example Cats Effect* those of its Cats Effect runtime. At this rate the latency, generator power
and temperature warnings and the unprocessed mails alerts fire after a minute or two. Add `curl -s localhost:8080/mails/process;` to the loop and
the mail backlog stops growing.

The open-meteo pool holds 4 ember clients (one connection each) for the 6 parallel requests of `/weather`, so some
requests wait for a client: pending acquires and acquire time on the keypool dashboard. Ember's own connection pool
can't export keypool metrics, hence the keypool of clients.

## Workflow

`grafana/generated/` is a committed lock dir: the reviewed artifact that gets applied.

1. Change `ExampleAlerts` / `ExampleDashboard`.
2. `sbt grafanaGenerate` and commit the diff. `GeneratedFilesSuite` fails `sbt test` while the lock dir is stale.
3. On a PR, CI runs `grafanaPlan` (dry run) against the real Grafana and shows what would change.
4. On merge, CI runs `grafanaApply`.

`grafanaPlan` / `grafanaApply` target the local Grafana with the pinned `admin` / `admin` login. Against another
Grafana, run the provisioner directly with a service account token (Editor, or folder/alerting write access):

```sh
GRAFANA_TOKEN=... sbt "grafanaProvisioner/run --dir example/grafana/generated --url https://grafana.example.com --dry-run"
```

| Flag               | Effect                                                                                  |
|--------------------|-----------------------------------------------------------------------------------------|
| `--dry-run`        | Print the plan only                                                                     |
| `--prune`          | Delete `oac4s-managed` dashboards and rule groups in managed folders that are no longer in the lock dir |
| `--allow-ui-edits` | Send `X-Disable-Provenance`, so rules stay editable in the UI                            |

Credentials: `--token` / `GRAFANA_TOKEN` win over `--user` + `--password` / `GRAFANA_USER` + `GRAFANA_PASSWORD`.

Prefer Pulumi state over the lock dir and tags? [`pulumi/`](pulumi/README.md) provisions the same resources with
Besom.

## Does it overwrite?

Yes. The lock dir is the source of truth:

- **Dashboards** are saved with `overwrite: true` and tagged `oac4s-managed`. They stay editable in the UI, but a UI
  edit shows up as an update in the next plan and is replaced on apply.
- **Rule groups** are replaced as a whole (`PUT .../rule-groups/{group}`), so rules dropped from a group are deleted.
  They get provenance `api` and are read-only in the UI unless `--allow-ui-edits`.
- **Folders** are created or renamed, never deleted.
- **Removed** dashboards and rule groups are only deleted with `--prune`.

The lock dir files are plain Grafana API JSON, so Terraform (`grafana_dashboard.config_json`) or the Grafana
Operator can consume them instead of the provisioner.
