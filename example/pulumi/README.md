# Provisioning the example with Pulumi (Besom)

The same folders, dashboards and alert rule groups as `sbt grafanaApply`, declared as Pulumi resources with
`modules/grafana-besom`. Pulumi state, not the `oac4s-managed` tag, decides what is managed: anything dropped from
`ExampleStack.manifest` is deleted on `pulumi up`, folders included.

Use either this or `sbt grafanaApply` on one Grafana: dashboard and rule uids are global, so both would claim the
same resources. Start from a fresh lgtm (`docker compose down`) when switching.

## Run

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

Besom writes its sbt plugin to `project/src/main/scala*/Besom*.scala` and `.besom-pulumi-plugins.json` in the repo
root on first run; both are gitignored.

## Alerts to Telegram

1. Create a bot with [@BotFather](https://t.me/BotFather) (`/newbot`) and keep its token.
2. Add the bot to a group (or message it directly), send a message, and read the chat id from
   `https://api.telegram.org/bot<token>/getUpdates` (`message.chat.id`, negative for groups).
3. Configure the stack and apply:

```sh
pulumi config set telegramChatId -- -1001234567890
pulumi config set --secret telegramBotToken 123456:ABC...
pulumi up    # + contact point "telegram", mute timing, notification policy
```

Every alert goes to the chat, grouped by `alertname` and `alert_id`. No-data rules of `ShowNoData` alerts
(`oac4s_notify=false`) are routed through an always-active mute timing, so they show in Grafana but never notify.
Grafana has one policy tree per organization: Pulumi now owns it, and `pulumi destroy` resets it to the default.
Without `telegramChatId` no notification resources are created.

## Against another Grafana

Create a stack with its own config, keeping the login secret:

```sh
pulumi stack init prod
pulumi config set grafana:url https://grafana.example.com
pulumi config set --secret grafana:auth "$GRAFANA_TOKEN"
```
