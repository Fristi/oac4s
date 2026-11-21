// The semconv generator plugin is built from source in this repo.
lazy val root = (project in file(".")).dependsOn(RootProject(file("../sbt-oac4s-semconv")))
