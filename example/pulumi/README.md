# Provisioning the example with Pulumi (Besom)

The same folders, dashboards and alert rule groups as `sbt grafanaApply`, declared as Pulumi resources with
`modules/grafana-besom`. Use either this or `sbt grafanaApply` on one Grafana, not both: dashboard and rule uids are
global, so both would claim the same resources.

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
pulumi preview
pulumi up
pulumi destroy                               # removes everything, folders included
```

See [Pulumi (Besom)](../../docs-src/provisioning/pulumi.md) for the `grafana-besom` API, Telegram notifications and
provisioning another Grafana.
