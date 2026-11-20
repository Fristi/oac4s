package oac4s.alerts.conformance

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import oac4s.alerts.Signal
import scala.concurrent.duration.*

/** Runs a scenario's timeline against a backend and reports the first step that didn't hold. */
object ScenarioRunner:
  /** `Right(())` when every step held, otherwise a description of the first failing step. */
  def run(backend: AlertBackend, scenario: Scenario): IO[Either[String, Unit]] =
    backend
      .session(scenario)
      .use(session => Ref.of[IO, FiniteDuration](Duration.Zero).flatMap(clock => steps(session, clock, scenario.steps)))
      .handleError(e => Left(s"${e.getClass.getSimpleName}: ${e.getMessage}"))

  private def steps(s: Session, clock: Ref[IO, FiniteDuration], all: List[Step]): IO[Either[String, Unit]] =
    def advance(d: FiniteDuration) = s.advance(d) *> clock.update(_ + d)

    def failed(i: Int, step: Step, msg: String): IO[Either[String, Unit]] =
      clock.get.map(t => Left(s"step ${i + 1} (${describe(step)}) at t=${t.toSeconds}s: $msg"))

    /** Re-checks every `pollEvery` until `check` returns `None` or `budget` is used up. */
    def await[A](budget: FiniteDuration)(check: IO[Option[String]]): IO[Option[String]] =
      def loop(spent: FiniteDuration): IO[Option[String]] =
        check.flatMap {
          case None                                         => IO.pure(None)
          case Some(msg) if spent + s.pollEvery > budget     => IO.pure(Some(msg))
          case Some(_)                                      => advance(s.pollEvery) *> loop(spent + s.pollEvery)
        }
      loop(Duration.Zero)

    def instances(expected: Set[Instance]): IO[Option[String]] =
      s.observe.map(got => Option.when(got != expected)(mismatch(expected, got)))

    all.zipWithIndex.foldLeft(IO.pure(Right(())): IO[Either[String, Unit]]) { case (acc, (step, i)) =>
      acc.flatMap {
        case left @ Left(_) => IO.pure(left)
        case Right(()) =>
          step match
            case Step.Emit(run)   => (run(s) *> s.flush).as(Right(()))
            case Step.Advance(d)  => advance(d).as(Right(()))
            case Step.Expect(xs, within) =>
              await(within + s.settle)(instances(xs)).flatMap(_.fold(IO.pure(Right(())))(failed(i, step, _)))
            case Step.Hold(xs, d) =>
              def loop(left: FiniteDuration): IO[Option[String]] =
                instances(xs).flatMap {
                  case some @ Some(_)          => IO.pure(some)
                  case None if left <= Duration.Zero => IO.pure(None)
                  case None =>
                    val dt = s.pollEvery.min(left)
                    advance(dt) *> loop(left - dt)
                }
              loop(d).flatMap(_.fold(IO.pure(Right(())))(failed(i, step, _)))
            case Step.ExpectValue(signal, window, expected, tolerance) =>
              val check = s.value(signal, window).map { got =>
                val ok = (expected, got) match
                  case (None, None)       => true
                  case (Some(e), Some(g)) => tolerance.accepts(e, g)
                  case _                  => false
                Option.unless(ok)(s"expected value $expected ($tolerance), got $got")
              }
              await(s.settle)(check).flatMap(_.fold(IO.pure(Right(())))(failed(i, step, _)))
            case Step.ExpectValues(signal, window, by, expected, tolerance) =>
              val check = s.values(signal, window, by).map { got =>
                val ok = got.keySet == expected.keySet && expected.forall((g, e) => tolerance.accepts(e, got(g)))
                Option.unless(ok)(s"expected values $expected ($tolerance), got $got")
              }
              await(s.settle)(check).flatMap(_.fold(IO.pure(Right(())))(failed(i, step, _)))
      }
    }

  private def mismatch(expected: Set[Instance], got: Set[Instance]): String =
    def show(xs: Set[Instance]) = if xs.isEmpty then "{}" else xs.map(_.toString).toList.sorted.mkString("{", ", ", "}")
    val missing = expected -- got
    val extra   = got -- expected
    s"expected ${show(expected)}, got ${show(got)} (missing ${show(missing)}, unexpected ${show(extra)})"

  private def describe(step: Step): String = step match
    case Step.Emit(_)                   => "emit"
    case Step.Advance(d)                => s"advance ${d.toSeconds}s"
    case Step.Expect(_, w)              => if w == Duration.Zero then "expect" else s"expect within ${w.toSeconds}s"
    case Step.Hold(_, d)                => s"hold ${d.toSeconds}s"
    case Step.ExpectValue(sig, w, _, _) => s"value of ${sig.getClass.getSimpleName} over ${w.toSeconds}s"
    case Step.ExpectValues(sig, w, by, _, _) => s"values of ${sig.getClass.getSimpleName} by ${by.map(Signal.key).mkString(",")} over ${w.toSeconds}s"
