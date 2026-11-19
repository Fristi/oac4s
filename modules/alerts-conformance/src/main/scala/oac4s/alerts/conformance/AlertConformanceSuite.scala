package oac4s.alerts.conformance

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import munit.CatsEffectSuite
import scala.concurrent.duration.*

/** The conformance suite a backend extends in its own tests.
  *
  * Every scenario of [[scenarios]] runs concurrently against one [[backend]] (one container for real backends);
  * each then gets its own test asserting its outcome. Scenarios exercising a feature listed in [[gaps]] are
  * reported as ignored, with the reason in the test name, so known divergences stay visible.
  *
  * {{{
  * class MyBackendConformanceSuite extends AlertConformanceSuite:
  *   def backend = Resource.pure(MyBackend)
  * }}}
  */
abstract class AlertConformanceSuite extends CatsEffectSuite:
  override val munitIOTimeout: Duration = 20.minutes

  def backend: Resource[IO, AlertBackend]

  /** Features this backend knowingly diverges on, with the reason. */
  def gaps: Map[Feature, String] = Map.empty

  /** `Some(reason)` when the backend can't run here (e.g. no Docker); every scenario is then skipped. */
  def unavailable: Option[String] = None

  def scenarios: List[Scenario] = Catalog.all

  private def gapsOf(s: Scenario): List[String] =
    s.features.toList.flatMap(f => gaps.get(f).map(r => s"$f: $r"))

  private lazy val results = ResourceSuiteLocalFixture(
    "conformance-results",
    if unavailable.isDefined then Resource.pure(Map.empty[String, Either[String, Unit]])
    else
      backend.evalMap { b =>
        scenarios.filter(gapsOf(_).isEmpty).parTraverse(s => ScenarioRunner.run(b, s).map(s.id -> _)).map(_.toMap)
      }
  )

  override def munitFixtures = List(results)

  scenarios.foreach { s =>
    val name = s"${s.id}: ${s.description}"
    gapsOf(s) match
      case Nil =>
        test(name) {
          assume(unavailable.isEmpty, unavailable.getOrElse(""))
          results()(s.id).fold(msg => fail(msg), identity)
        }
      case reasons => test(s"$name [gap: ${reasons.mkString("; ")}]".ignore) {}
  }
