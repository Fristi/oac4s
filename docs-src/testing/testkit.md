# Testkit

The `alertsTestkit` module evaluates alerts in memory, on a clock you move by hand. Record metrics through test
algebras, advance time, and assert which alerts fire, at what severity and when. No Prometheus, Grafana or Datadog
is involved, and a test that covers an hour of traffic runs in milliseconds.

```scala
libraryDependencies ++= Seq(
  "oac4s"         %% "alertstestkit"     % "@VERSION@" % Test,
  "org.typelevel" %% "munit-cats-effect" % "2.1.0"     % Test
)
```

The testkit itself only needs `cats-effect-kernel` (any `Sync[F]`); munit-cats-effect is for the suites below.

## The pieces

| Piece | Role |
|---|---|
| `TestAlertRuntime.manual[F](alerts, evaluationInterval = 1.minute)` | Owns the clock, stores samples, evaluates the alerts |
| `rt.recorder: MetricRecorder[F]` | The sample sink every test algebra writes to |
| `TestCounterAlgebra[F](recorder)` | A `CounterAlgebra[F]`: records increments |
| `TestHistogramAlgebra[F](recorder)` | A `HistogramAlgebra[F]`: records `_bucket`, `_sum` and `_count` series, as Prometheus keeps a classic histogram |
| `TestGaugeAlgebra[F](recorder)` | A `GaugeAlgebra[F]`: a series holds its last value |
| `TestUpDownCounterAlgebra[F](recorder)` | An `UpDownCounterAlgebra[F]`: a series is the sum of its deltas |

The test algebras are ordinary algebras, so the code under test can take a `CounterAlgebra[F]` and never know it
runs against the testkit. They have no notion of time; only the runtime moves the clock.

## Metrics and alerts

```scala mdoc:silent
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import oac4s.*
import oac4s.alerts.*
import oac4s.alerts.testkit.*
import oac4s.filter.*
import scala.concurrent.duration.*

enum Handler derives LabelCodec:
  case Invoice, Refund

enum Outcome(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok     extends Outcome("ok")
  case Failed extends Outcome("failed")

object WebhookResult extends CounterDef[Long]("billing.webhook_result", ValueKind.LongKind):
  val handler = label[Handler]("handler")
  val outcome = label[Outcome]("outcome")

object WebhookLatency extends HistogramDef[Double]("billing.webhook_latency", Buckets.unsafeFrom(ValueKind.DoubleKind.withUnit("s"))(0.1, 0.3, 1.0)):
  val handler = label[Handler]("handler")

object QueueDepth extends GaugeDef[Long]("billing.queue_depth", ValueKind.LongKind):
  val handler = label[Handler]("handler")

object InFlight extends UpDownCounterDef[Long]("billing.in_flight", ValueKind.LongKind)

val failureRate = Alert.Ratio.unsafeFrom(
  id          = "webhook-failure-rate",
  description = "Webhook failure rate",
  signal      = Signal.ratio(WebhookResult)(base = Filter.All(), subset = WebhookResult.outcome === Outcome.Failed),
  window      = 10.minutes,
  warning     = Some(Percent(10)),
  critical    = Percent(50),
  minEvents   = Some(20)
)

val sustained = Alert.Count.unsafeFrom(
  id          = "webhook-failures-sustained",
  description = "Webhooks keep failing",
  signal      = Signal.count(WebhookResult)(WebhookResult.outcome === Outcome.Failed),
  window      = 5.minutes,
  critical    = 0,
  pendingFor  = Some(3.minutes)
)

val slow = Alert.Ratio.unsafeFrom(
  id          = "webhook-slow",
  description = "Share of webhooks slower than 300ms",
  signal      = Signal.fractionAbove(WebhookLatency)(0.3, Filter.All()),
  window      = 5.minutes,
  critical    = Percent(10),
  groupBy     = List(WebhookLatency.handler)
)

val deepQueue = Alert.Level.unsafeFrom(
  id          = "queue-deep",
  description = "Queue too deep",
  signal      = Signal.last(QueueDepth)(Filter.All()),
  window      = 5.minutes,
  critical    = 100L
)

val ok     = List(WebhookResult.handler := Handler.Invoice, WebhookResult.outcome := Outcome.Ok)
val failed = List(WebhookResult.handler := Handler.Invoice, WebhookResult.outcome := Outcome.Failed)

// Durations are kept in nanoseconds; print them readably.
extension (s: AlertState)
  def pretty: String = s match
    case AlertState.Inactive  => "Inactive"
    case AlertState.Pending(t) => s"Pending(${t.toCoarsest})"
    case AlertState.Firing(t)  => s"Firing(${t.toCoarsest})"
    case AlertState.NoData(t)  => s"NoData(${t.toCoarsest})"
```

## Firing

```scala mdoc:silent
val firing =
  for
    rt  <- TestAlertRuntime.manual[IO](List(failureRate))
    alg  = TestCounterAlgebra[IO](rt.recorder)
    ctr <- alg.unsafeCounter(WebhookResult)
    _   <- alg.add(ctr, 5L, failed*)    // 100% failures, but below minEvents
    _   <- rt.advance(1.minute)
    f0  <- rt.firing
    _   <- alg.add(ctr, 15L, ok*)       // 20 events, 25% failures
    _   <- rt.advance(1.minute)
    f1  <- rt.firing
    _   <- alg.add(ctr, 20L, failed*)   // 40 events, 62.5% failures
    _   <- rt.advance(1.minute)
    f2  <- rt.firing
    v   <- rt.value(failureRate)
  yield (f0, f1, f2, v)
```

```scala mdoc
firing.unsafeRunSync()
```

`firing` is the set of `(alert id, severity)` firing for any group as of the last evaluation tick. Each threshold
is its own rule, so an alert above both thresholds fires twice.

## The clock

- Time starts at 0 and only moves through `advance(d)`. A negative `d` fails with `IllegalArgumentException`.
- Rules are evaluated at every multiple of `evaluationInterval` in `(now, now + d]`, like Prometheus' rule loop. A
  sample recorded at the current time is first seen by the next tick:

```scala mdoc:silent
val ticks =
  for
    rt  <- TestAlertRuntime.manual[IO](List(sustained))
    alg  = TestCounterAlgebra[IO](rt.recorder)
    ctr <- alg.unsafeCounter(WebhookResult)
    _   <- rt.advance(30.seconds)
    _   <- alg.add(ctr, 1L, failed*)
    s0  <- rt.states             // no tick since the sample
    _   <- rt.advance(30.seconds) // tick at 1m
    s1  <- rt.states
    n   <- rt.now
  yield (s0.values.map(_.pretty), s1.values.map(_.pretty), n.toCoarsest)
```

```scala mdoc
ticks.unsafeRunSync()
```

- `manual` fails with `IllegalArgumentException` on duplicate alert ids or a non-positive `evaluationInterval`.

## States and history

Every `(alert, severity, group)` is an instance with an `AlertState`:

| State | Meaning |
|---|---|
| `Inactive` | the condition doesn't hold |
| `Pending(since)` | the condition holds, but not yet for `pendingFor` |
| `Firing(since)` | the condition held for `pendingFor` (immediately without it) |
| `NoData(since)` | the group has no data and the alert shows or notifies that (`ShowNoData`, `NotifyNoData`) |

`states` returns every instance evaluated so far as `Map[InstanceKey, AlertState]`, `active` only those firing or
in no-data state, and `history` every `Transition(at, alertId, severity, from, to, group)`, oldest first:

```scala mdoc:silent
val pending =
  for
    rt  <- TestAlertRuntime.manual[IO](List(sustained))
    alg  = TestCounterAlgebra[IO](rt.recorder)
    ctr <- alg.unsafeCounter(WebhookResult)
    _   <- alg.add(ctr, 1L, failed*)
    _   <- rt.advance(2.minutes)
    s   <- rt.states
    _   <- rt.advance(5.minutes)  // fires at 4m, resolves at 5m when the sample leaves (0, 5m]
    h   <- rt.history
  yield (s.values.map(_.pretty), h.map(t => s"${t.at.toCoarsest}: ${t.from.pretty} -> ${t.to.pretty}"))
```

```scala mdoc
pending.unsafeRunSync()
```

## Groups

A grouped alert has one instance per group: every expected group (the cross product of the grouping labels' closed
values) plus any other group seen in the data. `InstanceKey.group` holds the label values:

```scala mdoc:silent
val grouped =
  for
    rt  <- TestAlertRuntime.manual[IO](List(slow))
    hal  = TestHistogramAlgebra[IO](rt.recorder)
    h   <- hal.unsafeHistogram(WebhookLatency)
    _   <- List.fill(8)(0.05).traverse_(v => hal.record(h, v, WebhookLatency.handler := Handler.Invoice))
    _   <- List.fill(2)(0.8).traverse_(v => hal.record(h, v, WebhookLatency.handler := Handler.Invoice))
    _   <- List.fill(10)(0.05).traverse_(v => hal.record(h, v, WebhookLatency.handler := Handler.Refund))
    _   <- rt.advance(1.minute)
    a   <- rt.active
    vs  <- rt.values(slow.signal, slow.window, slow.groupKeys)
  yield (a.map((k, s) => k.group -> s.pretty), vs)
```

```scala mdoc
grouped.unsafeRunSync()
```

A group without data (fewer than `max(1, minEvents)` base events in the window) follows the alert's
`OnMissingData`; see [grouping and missing data](/alerts/grouping-missing-data).

## Values

For debugging and for asserting what a signal computes:

| Method | Returns |
|---|---|
| `value(alert)` | the alert's signal over its window, now |
| `value(signal, window)` | any signal over any window, now |
| `values(signal, window, keys)` | per group of `keys` (label key strings) where every leaf has base data |

Values include samples recorded at `now`, unlike evaluation. `None` means no value: a ratio without base events,
a histogram measure without observations.

## Gauges and up-down counters

A gauge series keeps its last value until the next record; an up-down counter series is the sum of its deltas.
Level series never go stale, and a level alert resolves as soon as the value drops:

```scala mdoc:silent
val levels =
  for
    rt  <- TestAlertRuntime.manual[IO](List(deepQueue))
    ga   = TestGaugeAlgebra[IO](rt.recorder)
    ua   = TestUpDownCounterAlgebra[IO](rt.recorder)
    g   <- ga.unsafeGauge(QueueDepth)
    u   <- ua.unsafeUpDownCounter(InFlight)
    _   <- ga.record(g, 150L, QueueDepth.handler := Handler.Invoice)
    _   <- ua.inc(u) *> ua.inc(u) *> ua.dec(u) *> ua.add(u, 5L)
    _   <- rt.advance(30.minutes)
    f0  <- rt.firing                // still firing: the gauge holds its value
    _   <- ga.record(g, 10L, QueueDepth.handler := Handler.Invoice)
    _   <- rt.advance(1.minute)
    f1  <- rt.firing
    n   <- rt.value(Signal.last(InFlight)(Filter.All()), 5.minutes)
  yield (f0, f1, n)
```

```scala mdoc
levels.unsafeRunSync()
```

## Invalid input

The test algebras reject what a real backend would: a negative counter increment, `NaN` on a histogram, a
non-finite gauge value or up-down amount. These fail the effect with `IllegalArgumentException`:

```scala mdoc:silent
val invalid =
  for
    rt  <- TestAlertRuntime.manual[IO](Nil)
    alg  = TestCounterAlgebra[IO](rt.recorder)
    ctr <- alg.unsafeCounter(WebhookResult)
    neg <- alg.add(ctr, -1L, ok*).attempt
    dup <- TestAlertRuntime.manual[IO](List(sustained, sustained)).attempt
  yield (neg.leftMap(_.getMessage), dup.leftMap(_.getMessage).void)
```

```scala mdoc
invalid.unsafeRunSync()
```

Labels are still checked at compile time: a test counter only accepts labels of its own definition.

```scala mdoc:fail
def recordForeign(alg: TestCounterAlgebra[IO], c: TestCounter[WebhookResult.type, Long]) =
  alg.add(c, 1L, WebhookLatency.handler := Handler.Invoice)
```

## Contextual labels

`withScope` decorates the test algebras like any other, so alerts on [contextual labels](/metrics/contextual-labels)
can be tested with the labels filled in from the fiber scope:

```scala mdoc:silent
enum Tenant derives LabelCodec:
  case Acme, Globex

val TenantKey = LabelKey[Tenant]("tenant")

object Requests extends CounterDef[Long]("requests", ValueKind.LongKind):
  val tenant = label(TenantKey)
```

```scala mdoc:compile-only
import oac4s.catseffect.*
import oac4s.context.*

val acmeTraffic = Alert.Count.unsafeFrom("acme-traffic", "Acme traffic", Signal.count(Requests)(Requests.tenant === Tenant.Acme), 5.minutes, critical = 2)

for
  rt    <- TestAlertRuntime.manual[IO](List(acmeTraffic))
  scope <- IOLocalLabelScope.create
  alg    = TestCounterAlgebra[IO](rt.recorder).withScope(scope)
  c     <- alg.unsafeCounter(Requests)
  _     <- scope.scoped(TenantKey := Tenant.Globex)(alg.add(c, 10L))
  _     <- scope.scoped(TenantKey := Tenant.Acme)(alg.add(c, 3L))
  _     <- rt.advance(1.minute)
  f     <- rt.firing   // Set(("acme-traffic", Critical))
yield f
```

## A full test suite

With munit-cats-effect, each test is a for-comprehension ending in assertions. This is the shape of the suites in
`modules/alerts-testkit/src/test` and of the [blocks](/blocks/overview)' alert tests
(`blocks/*-alerts/src/test`):

```scala mdoc:invisible
// munit derives test locations from the source file, which mdoc does not have.
given munit.Location = munit.Location.empty
```

```scala mdoc:compile-only
import munit.CatsEffectSuite

class WebhookAlertsSuite extends CatsEffectSuite:
  private def setup(alerts: Alert*) =
    for
      rt  <- TestAlertRuntime.manual[IO](alerts.toList)
      alg  = TestCounterAlgebra[IO](rt.recorder)
      ctr <- alg.unsafeCounter(WebhookResult)
    yield (rt, alg, ctr)

  test("failure rate: warning above 10%, critical above 50%, nothing below 20 events"):
    for
      (rt, alg, ctr) <- setup(failureRate)
      _  <- alg.add(ctr, 5L, failed*)
      _  <- rt.advance(1.minute)
      f0 <- rt.firing
      _  <- alg.add(ctr, 15L, ok*)
      _  <- rt.advance(1.minute)
      f1 <- rt.firing
      _  <- alg.add(ctr, 20L, failed*)
      _  <- rt.advance(1.minute)
      f2 <- rt.firing
    yield
      assertEquals(f0, Set.empty)
      assertEquals(f1, Set(failureRate.id -> Severity.Warning))
      assertEquals(f2, Set(failureRate.id -> Severity.Warning, failureRate.id -> Severity.Critical))

  test("sustained failures: pending for 3 minutes, then firing, resolved once the window is clean"):
    for
      (rt, alg, ctr) <- setup(sustained)
      _ <- alg.add(ctr, 1L, failed*)
      _ <- rt.advance(2.minutes)
      s <- rt.states
      _ <- rt.advance(5.minutes)
      h <- rt.history
    yield
      assertEquals(s, Map(InstanceKey(sustained.id, Severity.Critical) -> AlertState.Pending(1.minute)))
      assertEquals(
        h.map(t => t.at -> t.to),
        List(1.minute -> AlertState.Pending(1.minute), 4.minutes -> AlertState.Firing(4.minutes), 5.minutes -> AlertState.Inactive)
      )

  test("slow webhooks fire per handler"):
    for
      rt  <- TestAlertRuntime.manual[IO](List(slow))
      hal  = TestHistogramAlgebra[IO](rt.recorder)
      h   <- hal.unsafeHistogram(WebhookLatency)
      _   <- List(0.05, 0.05, 0.8).traverse_(v => hal.record(h, v, WebhookLatency.handler := Handler.Refund))
      _   <- rt.advance(1.minute)
      a   <- rt.active
    yield assertEquals(a.keySet, Set(InstanceKey(slow.id, Severity.Critical, Map("handler" -> "Refund"))))
```

The [blocks](/blocks/overview) test their default alerts the same way, for example `KeypoolAlertsSuite` drives
acquire latency through a `TestHistogramAlgebra` minute by minute:

```scala
for
  rt    <- TestAlertRuntime.manual[IO](alerts.all)
  ha     = TestHistogramAlgebra[IO](rt.recorder)
  h     <- ha.unsafeHistogram(KeypoolAcquireDuration)
  tick   = (1 to 20).toList.traverse_(_ => ha.record(h, 0.2, pool*)) *> rt.advance(1.minute)
  _     <- tick.replicateA_(3)
  early <- rt.firing
  _     <- tick.replicateA_(5)
  fired <- rt.firing
yield
  assertEquals(early, Set.empty, "pending for 5 minutes")
  assertEquals(fired, Set("keypool-acquire-latency" -> Severity.Warning))
```

The runtime works in any `Sync[F]`; `SyncIO` runs a test synchronously with `prog.unsafeRunSync()`.

## Relation to PromQL

The testkit evaluates the same semantics as the PromQL that [`alertsGrafana`](/backends/grafana-alerts) queries,
exactly, without Prometheus' `increase()` extrapolation:

- `increase` is the exact sum of deltas in `(at - window, at]`. Prometheus extrapolates to the window edges, so a
  count of 5 can read as 5.4 there. Keep test values clear of thresholds when you also run them on Prometheus.
- A count without data is 0 (`or vector(0)`); a ratio with an empty base has no value and never fires.
- `minEvents` requires `increase(base) >= n`.
- Quantiles follow `histogram_quantile` over the definition's buckets, interpolating within a bucket. `max` is
  `histogram_quantile(1, ...)`, the upper bound of the highest bucket with observations.
- Histogram measures and `fractionAbove` have no value without observations in the window.
- PromQL label matching applies: an absent label equals the empty string, so `=!=` matches series without the label.
- `last` and `avgOverTime` sum the per-series statistic (time-weighted mean); `maxOverTime` and `minOverTime` take
  the extreme over all series, including the value carried into the window.

[Conformance](/testing/conformance) runs the same scenarios against the testkit and real backends to keep this
true.
