---
layout: home

hero:
  name: "oac4s"
  text: "Observability as Code for Scala"
  tagline: Define metrics, alerts and dashboards once, as type-checked Scala values
  actions:
    - theme: brand
      text: Get Started
      link: /getting-started
    - theme: alt
      text: Introduction
      link: /introduction

features:
  - title: One source of truth
    details: A metric definition is a pure value. The same value creates the runtime instrument, declares alerts and builds dashboards.
  - title: Bounded cardinality
    details: Label values come from closed enums, so every metric has a known upper bound on its number of series.
  - title: Compile-time checked labels
    details: Labels are scoped to their metric. Recording or filtering with another metric's label does not compile.
  - title: Backend-neutral
    details: Emit through otel4s, render alerts for Grafana or Datadog, dashboards for Grafana, all from one model.
  - title: Testable alerts
    details: An in-memory runtime with a manual clock tells you which alerts fire, at what severity and when.
  - title: Ready-made blocks
    details: JVM, keypool and Cats Effect runtime metrics with alerts and dashboards that have sane defaults.
---
