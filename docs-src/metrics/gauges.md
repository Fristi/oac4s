# Gauges and up-down counters

Counters and histograms record events. Gauges and up-down counters record a value that exists at every instant:

- A `GaugeDef` holds the **last recorded value** of each label set: a temperature, a queue length sampled from
  elsewhere.
- An `UpDownCounterDef` holds the **sum of everything added**, positive or negative: open connections, queued
  items.

Both have the same closed, metric-scoped labels and validation as a [`CounterDef`](/metrics/counters).

```scala
libraryDependencies += "oac4s" %% "core" % "@VERSION@"
```

## 1. Define them

```scala mdoc
import oac4s.*

enum Queue derives LabelCodec:
  case Billing, Emails

enum Route derives LabelCodec:
  case Home, Checkout

object QueueDepth extends GaugeDef[Long]("queue.depth", ValueKind.LongKind, Some("Items waiting per queue")):
  val queue = label[Queue]("queue")

object ActiveRequests extends UpDownCounterDef[Long]("http.server.active_requests", ValueKind.LongKind):
  val route = label[Route]("route")

QueueDepth.maxSeries
```

Both constructors take `(name, kind, description = None, unit = None)`, like `CounterDef`. Typed kinds work the
same way (see [Typed values](/metrics/typed-values)): the example app records a `GaugeDef[Temperature]` with
`SquantsKinds.double(Celsius, "Cel")`.

## 2. Record

Gauges are recorded with a `GaugeAlgebra[F]`, up-down counters with an `UpDownCounterAlgebra[F]`. The testkit
versions write into a `MetricRecorder`; here one that collects the samples:

```scala mdoc:silent
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import oac4s.alerts.testkit.{MetricRecorder, TestGaugeAlgebra, TestUpDownCounterAlgebra}
import scala.concurrent.duration.*

val samples = collection.mutable.ListBuffer.empty[String]

val recorder: MetricRecorder[IO] = new:
  def now: IO[FiniteDuration] = IO.pure(Duration.Zero)
  def record(metric: String, labels: Map[String, String], delta: Double): IO[Unit] =
    IO(samples.synchronized(samples += s"$metric $labels += $delta"))
  def set(metric: String, labels: Map[String, String], value: Double): IO[Unit] =
    IO(samples.synchronized(samples += s"$metric $labels = $value"))

def run(io: IO[Unit]): List[String] =
  samples.clear()
  io.unsafeRunSync()
  samples.toList

val gauges  = TestGaugeAlgebra[IO](recorder)
val updowns = TestUpDownCounterAlgebra[IO](recorder)

val depth  = gauges.unsafeGauge(QueueDepth).unsafeRunSync()
val active = updowns.unsafeUpDownCounter(ActiveRequests).unsafeRunSync()
```

`record` sets the gauge's value for a label set:

```scala mdoc
run(gauges.record(depth, 12L, QueueDepth.queue := Queue.Billing))
```

`add` takes positive or negative amounts; `inc` and `dec` add one and minus one and need a `Numeric[A]`:

```scala mdoc
run(for
  _ <- updowns.inc(active, ActiveRequests.route := Route.Home)
  _ <- updowns.add(active, 3L, ActiveRequests.route := Route.Checkout)
  _ <- updowns.dec(active, ActiveRequests.route := Route.Home)
  _ <- updowns.add(active, -3, ActiveRequests.route := Route.Checkout)
yield ())
```

Like counter `add`, `record` and `add` take any value with an `Accepts[A, B]` instance, so `Int` literals and
quantities in other units work. Labels of other metrics don't compile:

```scala mdoc:fail
updowns.inc(active, QueueDepth.queue := Queue.Billing)
```

The testkit rejects values that aren't finite. `SquantsKinds.long` and the coulomb `Long` conversions round halves
away from zero, so adding `x` and then `-x` to an up-down counter always nets to zero.

## 3. The algebras

| `GaugeAlgebra[F]` | `UpDownCounterAlgebra[F]` | |
|---|---|---|
| `type Gauge[M, A]` | `type UpDownCounter[M, A]` | Backend instrument, nominal in `M` |
| `gauge` / `unsafeGauge` | `upDownCounter` / `unsafeUpDownCounter` | `Either[String, F[...]]` after `validate`, or throw |
| `record` | `add`, `inc`, `dec` | Record a value |
| `createGauge`, `recordValue` | `createUpDownCounter`, `addValue` | Protected hooks a backend implements |
| `GaugeAlgebra.Aux[F, G]` | `UpDownCounterAlgebra.Aux[F, U]` | Algebra with a known instrument type |

Implementations: `Otel4sGaugeAlgebra` (otel4s' synchronous gauge) and `Otel4sUpDownCounterAlgebra`
([otel4s backend](/metrics/otel4s)), `TestGaugeAlgebra` and `TestUpDownCounterAlgebra` ([testkit](/testing/testkit)),
and `withScope` for [contextual labels](/metrics/contextual-labels).

## 4. Querying levels

Both extend `LevelDef`, while counters and histograms extend `EventDef`. They have values, not events, so
`Signal.count` and `Signal.ratio` don't accept them:

```scala mdoc:silent
import oac4s.alerts.*
import oac4s.filter.*
```

```scala mdoc:fail
Signal.count(QueueDepth)(Filter.All())
```

Query their value within the window instead (see [Signals](/alerts/signals)):

| Signal | Value |
|--------|-------|
| `Signal.last(m)(filter)` | sum over the series of each one's latest value |
| `Signal.avgOverTime(m)(filter)` | sum over the series of each one's average |
| `Signal.maxOverTime(m)(filter)` | largest value of any series |
| `Signal.minOverTime(m)(filter)` | smallest value of any series |

and alert with `Alert.Level`, whose thresholds are in the metric's own type:

```scala mdoc:silent
val billingBacklog = Alert.Level.unsafeFrom(
  id          = "billing-queue-backlog",
  description = "Billing queue is backing up",
  signal      = Signal.last(QueueDepth)(QueueDepth.queue === Queue.Billing),
  window      = 10.minutes,
  critical    = 1000L,
  warning     = Some(500L)
)
```

A level alert resolves as soon as the value drops, not once the window passes, and a series that has a value never
goes missing again (the SDK keeps exporting it). See [Defining alerts](/alerts/defining-alerts).
