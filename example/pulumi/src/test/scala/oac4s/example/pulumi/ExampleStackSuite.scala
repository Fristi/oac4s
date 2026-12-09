package oac4s.example.pulumi

import oac4s.example.monitoring.ExampleGrafana
import com.grafana.relocated.jackson.databind.ObjectMapper
import oac4s.grafana.provisioner.LockDir
import scala.jdk.CollectionConverters.*

/** The Pulumi program declares what the lock dir holds: same folders, dashboards and rules. */
class ExampleStackSuite extends munit.FunSuite:
  private val lock = ExampleGrafana.manifest

  test("same folders and dashboards as the lock dir manifest"):
    assertEquals(ExampleStack.manifest.folders.map(_.folder.uid), lock.folders.map(_.folder.uid))
    assertEquals(ExampleStack.manifest.folders.flatMap(_.dashboards.map(_.uid)), lock.folders.flatMap(_.dashboardsByUid.map(_._1)))

  test("same rule uids per folder as the lock dir manifest"):
    val mapper = ObjectMapper()
    val expected = LockDir.render(lock).collect { case (path, json) if path.contains("/alerting/") =>
      path.takeWhile(_ != '/') -> mapper.readTree(json).get("rules").elements.asScala.map(_.get("uid").asText).toSet
    }
    val actual = ExampleStack.manifest.folders.map(fr => fr.folder.uid -> fr.ruleGroups.flatMap(_.rules.map(_.uid)).toSet).toMap
    assertEquals(actual, expected)
