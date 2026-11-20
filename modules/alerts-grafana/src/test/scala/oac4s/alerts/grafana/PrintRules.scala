package oac4s.alerts.grafana

/** `sbt "alertsGrafana/Test/runMain oac4s.alerts.grafana.printRules"` prints the rendered rule group JSON. */
@main def printRules(): Unit =
  println(GrafanaAlertRenderer.unsafeFrom(GrafanaDatasource.Prometheus("prometheus"), folderUid = "oac4s").renderJson("billing", BillingAlerts.all ++ LatencyAlerts.all))
