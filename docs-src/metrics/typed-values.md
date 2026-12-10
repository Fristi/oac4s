# Typed values

Backends only record `Long` and `Double`. A `ValueKind[A]` describes how a metric's type `A` maps onto one of them,
and can carry the metric's OpenTelemetry (UCUM) unit. With a typed kind you record `Bytes(512)` or
`Milliseconds(420)` instead of bare numbers, and the compiler keeps units apart.

## 1. `contramap` and `withUnit`

`ValueKind.LongKind` and `ValueKind.DoubleKind` are the primitives. `contramap` maps a richer type onto one, and
`withUnit` attaches a UCUM unit such as `"By"`, `"s"` or `"ms"`:

```scala mdoc:silent
import oac4s.*

final case class ByteCount(n: Long)
val ByteCountKind: ValueKind[ByteCount] = ValueKind.LongKind.contramap[ByteCount](_.n).withUnit("By")
```

```scala mdoc
ByteCountKind.unit
ByteCountKind.toDouble(ByteCount(512))
```

- `contramap` composes: the outermost function runs first, and the current unit is kept.
- `withUnit` replaces the unit, also on a primitive kind (`ValueKind.DoubleKind.withUnit("s")`).
- `toDouble` converts a value to the `Double` it is recorded as, e.g. to compare it with a threshold.

```scala mdoc:silent
final case class KibiCount(n: Int)
val KibiKind = ByteCountKind.contramap[KibiCount](k => ByteCount(k.n * 1024L))
```

```scala mdoc
KibiKind.toDouble(KibiCount(2))
KibiKind.unit
ValueKind.LongKind.unit
```

## 2. Units and Prometheus names

A metric's `effectiveUnit` is its explicit `unit` if set, otherwise the one carried by its kind. It is used for the
exported instrument and for the Prometheus metric name that alerts and dashboards query:

```scala mdoc
import oac4s.promql.PrometheusNaming

object ResponseSize extends CounterDef[ByteCount]("http.response.size", ByteCountKind)
object ResponseKiB  extends CounterDef[ByteCount]("http.response.body", ByteCountKind, unit = Some("KiBy"))
object Plain        extends CounterDef[Long]("http.requests", ValueKind.LongKind)

ResponseSize.effectiveUnit
ResponseKiB.effectiveUnit
Plain.effectiveUnit

PrometheusNaming.counterName(ResponseSize)
PrometheusNaming.counterName(ResponseKiB)
PrometheusNaming.counterName(Plain)
```

`PrometheusNaming` mirrors Prometheus' default OTLP translation: dots become underscores, known UCUM units become a
suffix (`s` -> `seconds`, `ms` -> `milliseconds`, `By` -> `bytes`, `KiBy` -> `kibibytes`, `Cel` -> `celsius`,
`W` -> `watts`, ...), `x/s` becomes `x_per_second`, and counters end in `_total`. Units `"1"` and annotations like
`{request}` add no suffix, but a gauge with unit `"1"` gets `_ratio`. Gauges and up-down counters get no `_total`.
Histograms export `<name>_bucket`, `_sum` and `_count`.

## 3. `Accepts`

`add` and `record` take a value of any type `B` with an `Accepts[A, B]` instance and convert it to the metric's type
`A` first. Core provides:

| Instance | Accepts |
|----------|---------|
| `Accepts.same` | `A` itself and any subtype of `A` |
| `Accepts.intToLong` | `Int` into a `Long` metric |
| `Accepts.intToDouble` | `Int` into a `Double` metric |

```scala mdoc
summon[Accepts[Long, Int]](3)
summon[Accepts[Option[Int], Some[Int]]](Some(1))
```

Anything else doesn't compile:

```scala mdoc:fail
summon[Accepts[Int, Long]]
```

`inc` (and `dec`) need a `Numeric[A]` instead. Typed kinds usually have none, so use `add` with an explicit
quantity.

To try the conversions below, a testkit counter over a recorder that collects samples:

```scala mdoc:silent
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import oac4s.alerts.testkit.{MetricRecorder, TestCounterAlgebra, TestHistogramAlgebra}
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

val counters   = TestCounterAlgebra[IO](recorder)
val histograms = TestHistogramAlgebra[IO](recorder)
```

## 4. squants

```scala
libraryDependencies += "oac4s" %% "squants" % "@VERSION@"
```

`SquantsKinds` works for any squants unit of measure. You pick the unit to record in and its UCUM name:

| Kind | Records |
|------|---------|
| `SquantsKinds.double(in, otelUnit)` | `q.to(in)` as a `Double` |
| `SquantsKinds.long(in, otelUnit)` | `q.to(in)` rounded to a `Long`, halves away from zero |

A squants quantity's type is its dimension, not its unit, so a metric accepts a quantity in any unit of its
dimension without extra imports:

```scala mdoc:silent
import _root_.squants.information.{Bytes, Information, Kibibytes}
import _root_.squants.time.{Milliseconds, Seconds, Time}
import oac4s.squants.SquantsKinds

object Sent extends CounterDef[Information]("net.sent", SquantsKinds.long(Bytes, "By"))

object WebhookDuration
    extends HistogramDef[Time](
      "billing_service.webhook_duration",
      Buckets.unsafeFrom(SquantsKinds.double(Seconds, "s"))(Milliseconds(100), Milliseconds(300), Seconds(1), Seconds(5))
    )

val sent     = counters.unsafeCounter(Sent).unsafeRunSync()
val duration = histograms.unsafeHistogram(WebhookDuration).unsafeRunSync()
```

```scala mdoc
run(counters.add(sent, Kibibytes(2)))
WebhookDuration.bounds
run(histograms.record(duration, Milliseconds(420)))
```

A quantity of another dimension doesn't compile:

```scala mdoc:fail
counters.add(sent, Seconds(1))
```

`Information` has no `Numeric`, so `inc` doesn't compile either:

```scala mdoc:fail
counters.inc(sent)
```

## 5. coulomb

```scala
libraryDependencies += "oac4s" %% "coulomb" % "@VERSION@"
```

With coulomb the unit is part of the type: `Quantity[Long, Byte]`. `CoulombKinds` records the quantity's value:

| Kind | Metric type |
|------|-------------|
| `CoulombKinds.long[U](otelUnit)` | `Quantity[Long, U]` |
| `CoulombKinds.double[U](otelUnit)` | `Quantity[Double, U]` |

```scala mdoc:silent
import _root_.coulomb.*
import _root_.coulomb.syntax.*
import _root_.coulomb.units.info.Byte
import _root_.coulomb.units.si.Second
import _root_.coulomb.units.si.prefixes.{Kilo, Milli}
import oac4s.coulomb.CoulombKinds

object Received extends CounterDef[Quantity[Long, Byte]]("net.received", CoulombKinds.long[Byte]("By"))
object BusyTime extends CounterDef[Quantity[Double, Milli * Second]]("worker.busy", CoulombKinds.double[Milli * Second]("ms"))

val received = counters.unsafeCounter(Received).unsafeRunSync()
val busy     = counters.unsafeCounter(BusyTime).unsafeRunSync()
```

The exact unit works as is:

```scala mdoc
run(counters.add(received, 2048L.withUnit[Byte]))
```

Other units need `import oac4s.coulomb.given`, and the error says so:

```scala mdoc:fail
counters.add(received, 2L.withUnit[Kilo * Byte])
```

With the import, a metric accepts any quantity convertible to its unit, of any value type:

```scala mdoc
import oac4s.coulomb.given

run(counters.add(received, 2L.withUnit[Kilo * Byte]))
run(counters.add(busy, 1.5.withUnit[Second]))
run(counters.add(received, 2.5.withUnit[Byte]))
```

- Into a `Long` metric, `Long` quantities scaled by a whole factor (bytes to bytes, kilobytes to bytes) are
  converted exactly. Other conversions round to the nearest whole unit, halves away from zero.
- Into a `Double` metric, values are converted with coulomb's coefficient.

Incompatible dimensions still don't compile:

```scala mdoc:fail
counters.add(received, 1L.withUnit[Second])
```

Histogram buckets and observations work the same way, e.g.
`Buckets.unsafeFrom(CoulombKinds.double[Second]("s"))(0.05.withUnit[Second], 0.25.withUnit[Second])` with
`record(h, 100L.withUnit[Milli * Second])`.

## 6. Thresholds in the metric's type

Alerts on histograms, gauges and up-down counters take thresholds in the metric's own type and convert them with
its kind, so `critical = Seconds(2)` works for a histogram recorded in seconds from any time unit. See
[Defining alerts](/alerts/defining-alerts). Dashboards do the same with `Threshold.of(h)(Milliseconds(500))`
(see [Dashboards](/dashboards/dashboards)).
