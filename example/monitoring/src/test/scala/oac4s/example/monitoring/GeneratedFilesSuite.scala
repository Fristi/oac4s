package oac4s.example.monitoring

import oac4s.grafana.provisioner.LockDir

/** The committed lock dir must match the Scala definitions; it is what gets applied to Grafana. */
class GeneratedFilesSuite extends munit.FunSuite:
  test("example/grafana/generated is up to date"):
    val expected = LockDir.render(ExampleGrafana.manifest)
    val actual   = LockDir.files(ExampleGrafana.lockDir)
    val stale    = (expected.keySet ++ actual.keySet).filter(k => expected.get(k) != actual.get(k)).toList.sorted
    assert(stale.isEmpty, s"stale or missing files: ${stale.mkString(", ")}. Run `sbt grafanaGenerate` and commit the result.")
