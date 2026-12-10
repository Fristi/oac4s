# Lock dir and provisioner

Alerts and dashboards are Scala values. To get them into Grafana, render them into a **lock dir**: a committed
directory of plain Grafana API JSON. The lock dir is the reviewed artifact; the provisioner (`grafanaProvisioner`)
reconciles it with a live Grafana over its HTTP API, like `terraform plan` and `apply`.

```scala
libraryDependencies += "oac4s" %% "grafanaprovisioner" % "@VERSION@"
```

## The workflow

1. Change your alerts or dashboards.
2. Regenerate the lock dir and commit the diff. A golden test fails `sbt test` while the lock dir is stale.
3. On a pull request, CI runs a dry run against the real Grafana and shows what would change.
4. On merge, CI applies it.

## 1. Build a manifest

A `Manifest` lists folders and, per folder, dashboards and rule groups as Grafana API JSON. Render them with
`GrafanaDashboardRenderer.renderJson` and `GrafanaAlertRenderer.renderJson`. The example does it in
`example/monitoring/src/main/scala/oac4s/example/monitoring/Generate.scala`, one folder for its own alerts and
dashboard and one per [block](/blocks/overview):

```scala mdoc:silent
import oac4s.alerts.grafana.GrafanaAlertRenderer
import oac4s.dashboards.grafana.GrafanaDashboardRenderer
import oac4s.example.monitoring.{ExampleAlerts, ExampleDashboard}
import oac4s.grafana.GrafanaDatasource
import oac4s.grafana.provisioner.*
import scala.concurrent.duration.*

val datasource = GrafanaDatasource.Prometheus("prometheus")
val folder     = Folder("oac4s-example", "oac4s example")

// Grafana evaluates on a 10s base tick; group intervals must be a multiple of it.
val rules      = GrafanaAlertRenderer.unsafeFrom(datasource, folderUid = folder.uid, interval = 10.seconds)
val dashboards = GrafanaDashboardRenderer(datasource)

val manifest: Manifest = Manifest.unsafeFrom(List(
  FolderResources(
    folder,
    dashboards = List(dashboards.renderJson(ExampleDashboard.dashboard)),
    ruleGroups = List(rules.renderJson("example", ExampleAlerts.all))
  )
))
```

- `Folder(uid, title)`: the folder's uid is the lock dir directory name.
- `FolderResources(folder, dashboards = Nil, ruleGroups = Nil)`: dashboards are identified by their `uid`, rule
  groups by their `title` (the group name passed to `renderJson`).
- `Manifest.from` rejects duplicate folder uids; `unsafeFrom` throws instead.

## 2. Write the lock dir

`LockDir.render` gives the files, keyed by relative path:

```scala mdoc
LockDir.render(manifest).keys.toList.sorted
```

```text
<dir>/<folderUid>/folder.json              {"uid": ..., "title": ...}
<dir>/<folderUid>/dashboards/<uid>.json    dashboard model
<dir>/<folderUid>/alerting/<group>.json    rule group provisioning body
```

Output is pretty-printed and stable, so regenerating unchanged definitions gives no diff. `LockDir.write(dir,
manifest)` replaces the JSON files in `dir` (removing emptied directories) and returns the written paths. The
example's `@main def generate()`, run by `sbt grafanaGenerate`, is one line:

```scala mdoc:compile-only
import java.nio.file.Path
import oac4s.example.monitoring.ExampleGrafana

LockDir.write(Path.of("example/grafana/generated"), ExampleGrafana.manifest).foreach(p => println(s"wrote $p"))
```

`LockDir.read(dir)` parses a lock dir back into a `Manifest`, which is what the provisioner applies.

## 3. Fail the build when it is stale

The golden test compares the rendered manifest with the files on disk
(`example/monitoring/src/test/scala/oac4s/example/monitoring/GeneratedFilesSuite.scala`):

```scala
class GeneratedFilesSuite extends munit.FunSuite:
  test("example/grafana/generated is up to date"):
    val expected = LockDir.render(ExampleGrafana.manifest)
    val actual   = LockDir.files(ExampleGrafana.lockDir)
    val stale    = (expected.keySet ++ actual.keySet).filter(k => expected.get(k) != actual.get(k)).toList.sorted
    assert(stale.isEmpty, s"stale or missing files: ${stale.mkString(", ")}. Run `sbt grafanaGenerate` and commit the result.")
```

Run it with the repo root as working directory, and put the lock dir on the test classpath so sbt 2's incremental
`test` reruns it when the files change:

```scala
lazy val exampleMonitoring = (project in file("example/monitoring"))
  .settings(
    run / fork := true,
    run / baseDirectory := (ThisBuild / baseDirectory).value,
    Test / fork := true,
    Test / baseDirectory := (ThisBuild / baseDirectory).value,
    Test / unmanagedResourceDirectories += (ThisBuild / baseDirectory).value / "example/grafana/generated"
  )
```

## 4. Plan and apply

The provisioner is a main class, `oac4s.grafana.provisioner.ProvisionerMain`:

```text
provision --dir <lock dir> --url <grafana url> [--dry-run] [--prune] [--allow-ui-edits]
          [--token <t> | --user <u> --password <p>]
```

| Flag                 | Effect                                                                                          |
|----------------------|-------------------------------------------------------------------------------------------------|
| `--dir`              | lock dir to apply (required)                                                                    |
| `--url`              | Grafana base URL (required; falls back to `GRAFANA_URL`)                                        |
| `--dry-run`          | print the plan only                                                                             |
| `--prune`            | delete `oac4s-managed` dashboards, and rule groups in managed folders, that are no longer in the lock dir |
| `--allow-ui-edits`   | send `X-Disable-Provenance`, so rules stay editable in the UI                                   |
| `--token`            | service account token                                                                           |
| `--user`, `--password` | basic auth                                                                                    |

Credentials: `--token`, then `GRAFANA_TOKEN`, win over `--user` + `--password` (each falling back to
`GRAFANA_USER` / `GRAFANA_PASSWORD`). Use a service account token with Editor role, or folder and alerting write
access. Without any, the provisioner exits with an error, as it does for an unknown flag:

```scala mdoc
ProvisionerMain.parse(List("--dir", "example/grafana/generated", "--url", "http://localhost:3000", "--dry-run"))
ProvisionerMain.parse(List("--force"))
ProvisionerMain.auth(ProvisionerMain.Args(), Map("GRAFANA_USER" -> "admin", "GRAFANA_PASSWORD" -> "admin").get)
```

The plan prints one line per resource, `+` create, `~` update, `=` unchanged, `-` delete, followed by the counts:

```text
Plan for http://localhost:3000 from example/grafana/generated:
  + folder oac4s-example (oac4s example)
  + dashboard oac4s-example/oac4s-example
  + rule group oac4s-example/example
  ...
```

### The sbt aliases

The oac4s build wires the example up with three aliases, targeting the local Grafana of
`example/docker-compose.yml` with its pinned `admin` / `admin` login:

```scala
val localGrafana = "--dir example/grafana/generated --url http://localhost:3000 --user admin --password admin"

addCommandAlias("grafanaGenerate", "exampleMonitoring/run")
addCommandAlias("grafanaPlan", s"grafanaProvisioner/run $localGrafana --dry-run")
addCommandAlias("grafanaApply", s"grafanaProvisioner/run $localGrafana")
```

```sh
sbt grafanaGenerate   # render the example into example/grafana/generated
sbt grafanaPlan       # dry run against http://localhost:3000
sbt grafanaApply      # apply
```

Against another Grafana, run the provisioner directly with a token:

```sh
GRAFANA_TOKEN=... sbt "grafanaProvisioner/run --dir example/grafana/generated --url https://grafana.example.com --dry-run"
```

### From code

The same steps are available as an API:

```scala mdoc:compile-only
import java.nio.file.Path

val client = GrafanaClient("https://grafana.example.com", GrafanaAuth.Token(sys.env("GRAFANA_TOKEN")))
val opts   = ProvisionOptions(prune = false, allowUiEdits = false)

LockDir.read(Path.of("example/grafana/generated")).map { m =>
  val changes = Provisioner.plan(m, client, opts)
  changes.foreach(println)
  Provisioner.apply(changes, client, opts) // the changes performed, Unchanged left out
}
```

`GrafanaAuth` is `Token(token)` or `Basic(user, password)`. API errors surface as `GrafanaApiException` with the
HTTP `status`.

## Does it overwrite?

Yes. The lock dir is the source of truth:

- **Dashboards** are saved with `overwrite: true` and tagged `oac4s-managed` (`Provisioner.ManagedTag`). They stay
  editable in the UI, but a UI edit (or a move to another folder) shows up as an update in the next plan and is
  replaced on apply.
- **Rule groups** are replaced as a whole (`PUT /api/v1/provisioning/folder/{folderUid}/rule-groups/{group}`), so
  rules dropped from a group are deleted. They get provenance `api` and are read-only in the UI unless
  `--allow-ui-edits`.
- **Folders** are created, or renamed when the title differs, never deleted.
- **Removed** dashboards and rule groups are only deleted with `--prune`. Prune only touches dashboards tagged
  `oac4s-managed` and rule groups in folders the lock dir manages, so resources made elsewhere stay.

## In CI

A suggested pipeline, with a token in the CI secrets:

```sh
# every build: fails while the lock dir is stale
sbt test

# pull requests: show what would change
GRAFANA_TOKEN=$GRAFANA_TOKEN sbt "grafanaProvisioner/run --dir example/grafana/generated --url $GRAFANA_URL --dry-run"

# main branch: apply, deleting what was removed
GRAFANA_TOKEN=$GRAFANA_TOKEN sbt "grafanaProvisioner/run --dir example/grafana/generated --url $GRAFANA_URL --prune"
```

## Alternatives

The lock dir files are plain Grafana API JSON, so other tools can consume them instead of the provisioner:
Terraform (`grafana_dashboard.config_json`) or the Grafana Operator. To let Pulumi state decide ownership instead of
the `oac4s-managed` tag, see [Pulumi (Besom)](/provisioning/pulumi).
