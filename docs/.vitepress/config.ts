import { defineConfig } from 'vitepress'

export default defineConfig({
  base: '/',
  title: 'oac4s',
  description: 'Observability as Code for Scala: metrics, alerts and dashboards as type-checked values',
  themeConfig: {
    nav: [
      { text: 'Guide', link: '/getting-started' },
      { text: 'Blocks', link: '/blocks/overview' },
      { text: 'Example', link: '/example/walkthrough' },
    ],
    sidebar: [
      {
        text: 'Introduction',
        items: [
          { text: 'What is oac4s?', link: '/introduction' },
          { text: 'Getting Started', link: '/getting-started' },
        ],
      },
      {
        text: 'Metrics',
        items: [
          { text: 'Counters and labels', link: '/metrics/counters' },
          { text: 'Histograms', link: '/metrics/histograms' },
          { text: 'Gauges and up-down counters', link: '/metrics/gauges' },
          { text: 'Typed values', link: '/metrics/typed-values' },
          { text: 'Contextual labels', link: '/metrics/contextual-labels' },
          { text: 'otel4s backend', link: '/metrics/otel4s' },
        ],
      },
      {
        text: 'Alerts',
        items: [
          { text: 'Defining alerts', link: '/alerts/defining-alerts' },
          { text: 'Signals', link: '/alerts/signals' },
          { text: 'Grouping and missing data', link: '/alerts/grouping-missing-data' },
          { text: 'Composite signals', link: '/alerts/composite-signals' },
        ],
      },
      {
        text: 'Alert backends',
        items: [
          { text: 'Grafana alert rules', link: '/backends/grafana-alerts' },
          { text: 'Datadog monitors', link: '/backends/datadog-monitors' },
        ],
      },
      {
        text: 'Dashboards',
        items: [
          { text: 'Dashboards', link: '/dashboards/dashboards' },
          { text: 'Grafana dashboards', link: '/dashboards/grafana' },
        ],
      },
      {
        text: 'Testing',
        items: [
          { text: 'Testkit', link: '/testing/testkit' },
          { text: 'Conformance', link: '/testing/conformance' },
        ],
      },
      {
        text: 'Provisioning',
        items: [
          { text: 'Lock dir and provisioner', link: '/provisioning/lock-dir' },
          { text: 'Pulumi (Besom)', link: '/provisioning/pulumi' },
        ],
      },
      {
        text: 'Blocks',
        items: [
          { text: 'Overview', link: '/blocks/overview' },
          { text: 'JVM', link: '/blocks/jvm' },
          { text: 'Keypool', link: '/blocks/keypool' },
          { text: 'Cats Effect', link: '/blocks/cats-effect' },
          { text: 'sbt-oac4s-semconv', link: '/blocks/semconv-plugin' },
        ],
      },
      {
        text: 'More',
        items: [
          { text: 'Example walkthrough', link: '/example/walkthrough' },
          { text: 'Extending oac4s', link: '/extending' },
        ],
      },
    ],
  },
})
