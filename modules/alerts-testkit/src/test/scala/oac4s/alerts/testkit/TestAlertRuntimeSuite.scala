package oac4s.alerts.testkit

import cats.effect.{IO, SyncIO}
import munit.CatsEffectSuite
import oac4s.{CounterDef, LabelCodec, StringValued, ValueKind}
import oac4s.alerts.*
import oac4s.filter.*
import scala.concurrent.duration.*

enum Result(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok     extends Result("ok")
  case Failed extends Result("failed")

enum Kind derives LabelCodec:
  case Fatal, Transient

object Jobs extends CounterDef[Long]("jobs", ValueKind.LongKind):
  val result = label[Result]("result")
  val failure = label[Kind]("kind")

object OtherJobs extends CounterDef[Long]("other_jobs", ValueKind.LongKind):
  val result = label[Result]("result")

object Heartbeats extends CounterDef[Long]("heartbeats", ValueKind.LongKind)

object JobAlerts:
  val fatal = Alert.Count.unsafeFrom(
    id = "fatal-jobs",
    description = "fatal job failures",
    signal = Signal.count(Jobs)(Jobs.result === Result.Failed && Jobs.failure === Kind.Fatal),
    window = 10.minutes,
    critical = 5
  )

  val failureRate = Alert.Ratio.unsafeFrom(
    id = "job-failure-rate",
    description = "job failure rate",
    signal = Signal.ratio(Jobs)(base = Filter.All(), subset = Jobs.result === Result.Failed),
    window = 10.minutes,
    warning = Some(Percent(10)),
    critical = Percent(50),
    minEvents = Some(20)
  )

  val sustained = Alert.Count.unsafeFrom(
    id = "sustained-failures",
    description = "failures for a while",
    signal = Signal.count(Jobs)(Jobs.result === Result.Failed),
    window = 5.minutes,
    critical = 0,
    pendingFor = Some(3.minutes)
  )

  val noHeartbeat = Alert.Count.unsafeFrom(
    id = "no-heartbeat",
    description = "heartbeats stopped",
    signal = Signal.count(Heartbeats)(Filter.All()),
    window = 5.minutes,
    critical = 1,
    comparator = Comparator.Below
  )

class TestAlertRuntimeSuite extends CatsEffectSuite:
  private val ok     = List(Jobs.result := Result.Ok)
  private val fatalF = List(Jobs.result := Result.Failed, Jobs.failure := Kind.Fatal)
  private val trans  = List(Jobs.result := Result.Failed, Jobs.failure := Kind.Transient)

  private def setup(alerts: Alert*) =
    for
      rt   <- TestAlertRuntime.manual[IO](alerts.toList)
      alg   = TestCounterAlgebra[IO](rt.recorder)
      jobs <- alg.unsafeCounter(Jobs)
    yield (rt, alg, jobs)

  test("count alert fires above the threshold and resolves once events leave the window"):
    for
      (rt, alg, jobs) <- setup(JobAlerts.fatal)
      _  <- alg.add(jobs, 5L, fatalF*)
      _  <- rt.advance(1.minute)
      f0 <- rt.firing
      _  <- alg.add(jobs, 1L, fatalF*)
      _  <- rt.advance(1.minute)
      f1 <- rt.firing
      _  <- rt.advance(8.minutes) // t=10m: first batch (t=0) drops out of (0, 10m]
      f2 <- rt.firing
      _  <- rt.advance(1.minute) // t=11m: second batch (t=1m) drops out too
      v  <- rt.value(JobAlerts.fatal)
      h  <- rt.history
    yield
      assertEquals(f0, Set.empty, "5 is not above 5")
      assertEquals(f1, Set(JobAlerts.fatal.id -> Severity.Critical))
      assertEquals(f2, Set.empty)
      assertEquals(v, Some(0.0))
      assertEquals(h.map(t => (t.at, t.to)), List(2.minutes -> AlertState.Firing(2.minutes), 10.minutes -> AlertState.Inactive))

  test("ratio alert respects minEvents and does not fire without a base"):
    for
      (rt, alg, jobs) <- setup(JobAlerts.failureRate)
      _  <- rt.advance(1.minute)
      v0 <- rt.value(JobAlerts.failureRate)
      _  <- alg.add(jobs, 5L, trans*) // 100% failures, but only 5 events
      _  <- rt.advance(1.minute)
      f0 <- rt.firing
      _  <- alg.add(jobs, 15L, ok*) // 20 events, 25% failures -> warning only
      _  <- rt.advance(1.minute)
      f1 <- rt.firing
      _  <- alg.add(jobs, 20L, fatalF*) // 40 events, 62.5% failures -> both
      _  <- rt.advance(1.minute)
      f2 <- rt.firing
    yield
      assertEquals(v0, None)
      assertEquals(f0, Set.empty)
      assertEquals(f1, Set(JobAlerts.failureRate.id -> Severity.Warning))
      assertEquals(f2, Set(JobAlerts.failureRate.id -> Severity.Warning, JobAlerts.failureRate.id -> Severity.Critical))

  test("pendingFor: pending until the duration has elapsed, then firing, then resolved"):
    for
      (rt, alg, jobs) <- setup(JobAlerts.sustained)
      _ <- alg.add(jobs, 1L, trans*)
      _ <- rt.advance(2.minutes) // pending since 1m
      s <- rt.states
      _ <- rt.advance(5.minutes) // t=7m: fired at 4m, resolved at 5m (window (0, 5m] excludes the t=0 sample)
      f <- rt.firing
      h <- rt.history
    yield
      assertEquals(s, Map(InstanceKey(JobAlerts.sustained.id, Severity.Critical) -> AlertState.Pending(1.minute)))
      assertEquals(f, Set.empty)
      assertEquals(
        h.map(t => (t.at, t.to)),
        List(
          1.minute  -> AlertState.Pending(1.minute),
          4.minutes -> AlertState.Firing(4.minutes),
          5.minutes -> AlertState.Inactive
        )
      )

  test("pendingFor: a spike shorter than pendingFor never fires"):
    val shortWindow = Alert.Count.unsafeFrom(
      id = "short-window",
      description = "failures in a 1-minute window",
      signal = Signal.count(Jobs)(Jobs.result === Result.Failed),
      window = 1.minute,
      critical = 0,
      pendingFor = Some(3.minutes)
    )
    for
      rt  <- TestAlertRuntime.manual[IO](List(shortWindow))
      alg  = TestCounterAlgebra[IO](rt.recorder)
      c   <- alg.unsafeCounter(Jobs)
      _   <- rt.advance(30.seconds)
      _   <- alg.add(c, 3L, fatalF*) // seen only by the tick at 1m (1-minute window)
      _   <- rt.advance(10.minutes)
      h   <- rt.history
    yield assertEquals(h.map(_.to), List(AlertState.Pending(1.minute), AlertState.Inactive))

  test("Below with no data fires (no data counts as zero)"):
    for
      rt  <- TestAlertRuntime.manual[IO](List(JobAlerts.noHeartbeat))
      alg  = TestCounterAlgebra[IO](rt.recorder)
      hb  <- alg.unsafeCounter(Heartbeats)
      _   <- rt.advance(1.minute)
      f0  <- rt.firing
      _   <- alg.inc(hb)
      _   <- rt.advance(1.minute)
      f1  <- rt.firing
    yield
      assertEquals(f0, Set(JobAlerts.noHeartbeat.id -> Severity.Critical))
      assertEquals(f1, Set.empty)

  test("NotEq matches series where the label is absent; In matches any listed value"):
    val notFatal = Alert.Count.unsafeFrom("not-fatal", "x", Signal.count(Jobs)(Jobs.failure =!= Kind.Fatal), 5.minutes, critical = 2)
    val anyKind  = Alert.Count.unsafeFrom("any-kind", "x", Signal.count(Jobs)(Jobs.failure.in(Kind.Fatal, Kind.Transient)), 5.minutes, critical = 2)
    for
      (rt, alg, jobs) <- setup(notFatal, anyKind)
      _ <- alg.add(jobs, 3L, ok*) // no `kind` label at all
      _ <- alg.add(jobs, 3L, fatalF*)
      _ <- rt.advance(1.minute)
      a <- rt.value(notFatal)
      b <- rt.value(anyKind)
    yield
      assertEquals(a, Some(3.0))
      assertEquals(b, Some(3.0))

  test("samples are only seen by the next evaluation tick, and ticks align to the interval"):
    for
      (rt, alg, jobs) <- setup(JobAlerts.fatal)
      _  <- rt.advance(30.seconds) // no tick yet
      _  <- alg.add(jobs, 10L, fatalF*)
      f0 <- rt.firing
      _  <- rt.advance(30.seconds) // tick at 1m
      f1 <- rt.firing
      n  <- rt.now
    yield
      assertEquals(f0, Set.empty)
      assertEquals(f1, Set(JobAlerts.fatal.id -> Severity.Critical))
      assertEquals(n, 1.minute)

  test("invalid input is rejected"):
    for
      (rt, alg, jobs) <- setup(JobAlerts.fatal)
      neg  <- alg.add(jobs, -1L, ok*).attempt
      back <- rt.advance((-1).second).attempt
      dup  <- TestAlertRuntime.manual[IO](List(JobAlerts.fatal, JobAlerts.fatal)).attempt
      ivl  <- TestAlertRuntime.manual[IO](List(JobAlerts.fatal), evaluationInterval = Duration.Zero).attempt
    yield
      assert(neg.left.exists(_.isInstanceOf[IllegalArgumentException]), neg)
      assert(back.isLeft)
      assert(dup.left.exists(_.getMessage.contains("duplicate alert ids: fatal-jobs")), dup)
      assert(ivl.left.exists(_.isInstanceOf[IllegalArgumentException]), ivl)

  test("counters only accept labels of their own definition"):
    // Control: the same shape with the counter's own label compiles.
    assertEquals(
      compileErrors("(alg: TestCounterAlgebra[IO], c: TestCounter[Jobs.type, Long]) => alg.add(c, 1L, Jobs.result := Result.Ok)"),
      ""
    )
    val errs = compileErrors(
      "(alg: TestCounterAlgebra[IO], c: TestCounter[Jobs.type, Long]) => alg.add(c, 1L, OtherJobs.result := Result.Ok)"
    )
    assert(errs.contains("Found:") || errs.contains("type mismatch"), errs)

  test("runs synchronously in SyncIO"):
    val prog =
      for
        rt  <- TestAlertRuntime.manual[SyncIO](List(JobAlerts.fatal))
        alg  = TestCounterAlgebra[SyncIO](rt.recorder)
        c   <- alg.unsafeCounter(Jobs)
        _   <- alg.add(c, 6L, fatalF*)
        _   <- rt.advance(1.minute)
        f   <- rt.firing
      yield f
    val got: Set[(String, Severity)] = prog.unsafeRunSync()
    assertEquals(got, Set(JobAlerts.fatal.id -> Severity.Critical))
