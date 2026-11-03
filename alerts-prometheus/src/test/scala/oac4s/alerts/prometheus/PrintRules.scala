package oac4s.alerts.prometheus

/** `sbt "alertsPrometheus/Test/runMain oac4s.alerts.prometheus.printRules"` prints the rendered rule file. */
@main def printRules(): Unit = println(PrometheusRenderer.render("billing", BillingAlerts.all))
