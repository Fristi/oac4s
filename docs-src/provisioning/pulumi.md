# Pulumi (Besom)

`grafanaBesom` declares folders, dashboards and alert rule groups as Pulumi resources of the Grafana provider,
through [Besom](https://virtuslab.github.io/besom/). Pulumi state, not the `oac4s-managed` tag of the
[lock dir provisioner](/provisioning/lock-dir), decides what is managed: anything dropped from the manifest is
deleted on `pulumi up`, folders included.

```scala
libraryDependencies += "oac4s" %% "grafanabesom" % "@VERSION@"
```

It brings in `besom-core` 0.5.2 and `besom-grafana` 0.19.2-core.0.5 (the pulumiverse/grafana provider).

::: warning One owner per Grafana
Dashboard and rule uids are global in Grafana, so use either Pulumi or `sbt grafanaApply` on one Grafana, not both:
they would claim the same resources. Start from a fresh Grafana when switching (`docker compose down` for the
example).
:::

## 1. Build a manifest

The Besom manifest mirrors the provisioner's, with its own types in `oac4s.grafana.besom`: rule groups are typed
rather than JSON, since the provider takes rules as structured arguments.

| Type                                                   | What                                                                  |
|--------------------------------------------------------|-----------------------------------------------------------------------|
| `Folder(uid, title)`                                   | a folder                                                              |
| `Dashboard.from(json)` / `unsafeFrom(json)`            | a dashboard model (`GrafanaDashboardRenderer.renderJson`); fails without a `uid` or on invalid JSON |
| `BesomAlertRenderer.from(datasource, interval = 1.minute)` | renders alerts as typed rule groups; `interval` must be whole seconds |
| `renderer.render(group, alerts): RuleGroup`            | `RuleGroup(name, intervalSeconds, rules)`, the folder is supplied when provisioning |
| `renderer.rules(alert): List[Rule]`                    | the rules of one alert                                                |
| `FolderResources(folder, dashboards = Nil, ruleGroups = Nil)` | what goes in a folder                                          |
| `Manifest.from(folders)` / `unsafeFrom(folders)`       | rejects duplicate folder uids, dashboard uids and rule group names within a folder |

The rules are exactly those of `GrafanaAlertRenderer` (same queries, thresholds, labels and no-data handling),
converted field by field. The example program (`example/pulumi/src/main/scala/oac4s/example/pulumi/Main.scala`)
reuses the folders and alerts of the lock dir example:

```scala
import besom.*
import oac4s.blocks.jvm.dashboard.{JvmDashboard, JvmDashboardConfig}
import oac4s.dashboards.grafana.GrafanaDashboardRenderer
import oac4s.example.monitoring.{ExampleAlerts, ExampleDashboard, ExampleGrafana as G}
import oac4s.grafana.besom.*
import scala.concurrent.duration.*

object ExampleStack:
  private def folder(f: oac4s.grafana.provisioner.Folder) = Folder(f.uid, f.title)

  private val dashboards = GrafanaDashboardRenderer(G.datasource)
  private def dashboard(json: String) = Dashboard.unsafeFrom(json)

  // Grafana evaluates on a 10s base tick; group intervals must be a multiple of it.
  private val alerts = BesomAlertRenderer.unsafeFrom(G.datasource, interval = 10.seconds)
  private val blocks = BesomAlertRenderer.unsafeFrom(G.datasource, interval = 1.minute)

  val manifest: Manifest = Manifest.unsafeFrom(List(
    FolderResources(
      folder(G.folder),
      List(dashboard(dashboards.renderJson(ExampleDashboard.dashboard))),
      List(alerts.render("example", ExampleAlerts.all))
    ),
    FolderResources(
      folder(G.jvmFolder),
      List(dashboard(dashboards.renderJson(JvmDashboard.unsafeFrom(JvmDashboardConfig(alerts = G.jvmAlerts.all))))),
      List(blocks.render("jvm", G.jvmAlerts.all))
    )
    // ... keypool and Cats Effect folders alike
  ))
```

## 2. Provision it

`GrafanaBesom.provision(manifest, provider = None)` declares the resources inside `Pulumi.run`. Without an explicit
provider it uses the stack config's `grafana:url` and `grafana:auth`.

```scala
@main def main(): Unit = Pulumi.run {
  val provisioned = GrafanaBesom.provision(ExampleStack.manifest)
  Stack(provisioned).exports(
    dashboards = provisioned.flatMap(_.dashboards.map(_.url).sequence)
  )
}
```

It returns `Output[Provisioned]` with the `folders`, `dashboards` and `ruleGroups` resources. Logical names derive
from uids, so edits update resources in place:

| Resource                    | Logical name                    |
|-----------------------------|---------------------------------|
| `grafana.oss.Folder`        | `folder-<folderUid>`            |
| `grafana.oss.Dashboard`     | `dashboard-<dashboardUid>` (with `overwrite = true`) |
| `grafana.alerting.RuleGroup`| `rulegroup-<folderUid>-<group>` |

Dashboards and rule groups take the folder resource's `uid` output, so Pulumi creates folders first.

## 3. Notifications

`GrafanaBesom.notifications(n, provider = None)` declares contact points, a mute timing and the organization's
notification policy tree.

```scala
val bot = Integration.Telegram(botToken = config.requireString("telegramBotToken"), chatId = chatId)
GrafanaBesom.notifications(Notifications.unsafeFrom(ContactPoint("telegram", List(bot))))
```

| Type                                                   | Fields                                                                 |
|--------------------------------------------------------|------------------------------------------------------------------------|
| `Integration.Telegram`                                 | `botToken: Input[String]`, `chatId: String`, `messageThreadId: Option[String] = None` (topic in a forum group), `silent: Boolean = false` |
| `ContactPoint`                                         | `name`, `integrations: List[Integration]`; Grafana sends to all of them |
| `Route`                                                | `matchers: Map[String, String]` (exact values), `contactPoint`          |
| `Notifications.from` / `unsafeFrom`                    | see below                                                              |

`Notifications.from` parameters:

| Parameter        | Default                       | Meaning                                       |
|------------------|-------------------------------|-----------------------------------------------|
| `default`        | required                      | contact point for alerts no route matches     |
| `routes`         | `Nil`                         | alerts go to the first matching route         |
| `groupBy`        | `List("alertname", "alert_id")` | labels alerts are grouped into one notification by |
| `groupWait`      | `30.seconds`                  | whole seconds                                 |
| `groupInterval`  | `5.minutes`                   | whole seconds                                 |
| `repeatInterval` | `4.hours`                     | whole seconds                                 |

It reports different contact points sharing a name, a blank contact point name, a contact point without
integrations, a Telegram integration without a chat id, a route without matchers, and durations that aren't whole
seconds.

Secrets are Besom `Input`s, so a secret stack config value stays encrypted in Pulumi state; plain strings work too,
e.g. in tests.

What gets created:

- one `alerting.ContactPoint` per contact point (`contactpoint-<name>`)
- the always-active mute timing `oac4s-always-muted` (`GrafanaBesom.AlwaysMuted`, resource `mutetiming-oac4s-always-muted`)
- the `notification-policy` tree: a first policy routing `oac4s_notify=false` through the mute timing, then the
  routes. No-data companion rules of `ShowNoData` alerts carry that label, so they show in Grafana but never notify.

Grafana has one policy tree per organization: Pulumi owns it after `pulumi up`, replacing any policies set up
elsewhere, and `pulumi destroy` resets it to Grafana's default.

## Running the example

Needs the [Pulumi CLI](https://www.pulumi.com/docs/install/) and Besom's language plugin:

```sh
pulumi plugin install language scala 0.5.2 --server github://api.github.com/VirtusLab/besom

docker compose -f example/docker-compose.yml up -d

cd example/pulumi
export PULUMI_CONFIG_PASSPHRASE=""          # local file backend, no secrets worth encrypting
export BESOM_SBT_MODULE=examplePulumi        # Pulumi runs `sbt examplePulumi/run` in the repo root
pulumi login "file://$PWD/.state"
pulumi stack select --create local           # config in Pulumi.local.yaml
pulumi preview                               # 4 folders, 4 dashboards, 4 rule groups
pulumi up
pulumi destroy                               # removes everything, folders included
```

`Pulumi.yaml` sets `runtime: scala` and `main: ../../`, the root sbt build. `examplePulumi` runs forked, so the
Pulumi engine's env vars (set on sbt by Besom's language host) reach the program. On first run Besom writes its sbt
plugin to `project/src/main/scala*/Besom*.scala` and `.besom-pulumi-plugins.json` in the repo root; both are
gitignored. The stack exports `dashboards` (their URLs) and `telegram` (whether notifications are set up).

### Alerts to Telegram

1. Create a bot with [@BotFather](https://t.me/BotFather) (`/newbot`) and keep its token.
2. Add the bot to a group (or message it directly), send a message, and read the chat id from
   `https://api.telegram.org/bot<token>/getUpdates` (`message.chat.id`, negative for groups).
3. Configure the stack and apply:

```sh
pulumi config set telegramChatId -- -1001234567890
pulumi config set --secret telegramBotToken 123456:ABC...
pulumi up    # + contact point "telegram", mute timing, notification policy
```

Without `telegramChatId` the example creates no notification resources:

```scala
val telegram = config.getString("telegramChatId").flatMap {
  case None => Output(None)
  case Some(chatId) =>
    val bot = Integration.Telegram(botToken = config.requireString("telegramBotToken"), chatId = chatId)
    GrafanaBesom.notifications(Notifications.unsafeFrom(ContactPoint("telegram", List(bot)))).map(Some(_))
}
```

Every alert goes to the chat, grouped by `alertname` and `alert_id`.

### Against another Grafana

Create a stack with its own config, keeping the login secret:

```sh
pulumi stack init prod
pulumi config set grafana:url https://grafana.example.com
pulumi config set --secret grafana:auth "$GRAFANA_TOKEN"
```

`grafana:auth` takes a service account token or `user:password` (the local stack uses `admin:admin`).
