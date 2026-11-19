package oac4s.alerts.conformance

import cats.effect.{IO, Resource}

/** The reference implementation passes the whole catalog. */
class TestkitConformanceSuite extends AlertConformanceSuite:
  def backend: Resource[IO, AlertBackend] = Resource.pure(TestkitBackend)
