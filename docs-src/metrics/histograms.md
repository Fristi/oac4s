# Histograms

A `HistogramDef` records a distribution of observations (latencies, payload sizes) into explicit buckets. It has
the same closed, metric-scoped labels as a [`CounterDef`](/metrics/counters), plus bucket boundaries given in the
metric's own type.

```scala
libraryDependencies += "oac4s" %% "core" % "@VERSION@"
```

## 1. Choose the buckets

`Buckets.from(kind)(boundaries*)` converts each boundary with the kind and validates the result. The converted
boundaries must be non-empty, finite and strictly increasing:

```scala mdoc:silent
import oac4s.*

val SecondsKind = ValueKind.DoubleKind.withUnit("s")
```

```scala mdoc
Buckets.from(SecondsKind)(0.05, 0.1, 0.3, 1.0)
Buckets.from(SecondsKind)()
Buckets.from(SecondsKind)(0.1, 0.1)
Buckets.from(SecondsKind)(1.0, Double.PositiveInfinity)
```

`Buckets.unsafeFrom` takes the same arguments and throws `IllegalArgumentException` with the `Left` message. Use it
in static definitions. The implicit `+Inf` bucket always follows the last boundary, so don't list it.

Boundaries are given in the metric's type and converted by its kind. With a typed kind you can write them in any
compatible unit, e.g. `Milliseconds(50)` for a histogram recorded in seconds (see
[Typed values](/metrics/typed-values)):

```scala mdoc:silent
final case class Millis(n: Long)
val MillisAsSeconds: ValueKind[Millis] = ValueKind.DoubleKind.contramap[Millis](_.n / 1000.0).withUnit("s")
```

```scala mdoc
Buckets.unsafeFrom(MillisAsSeconds)(Millis(50), Millis(250), Millis(1000)).bounds
```

## 2. Define the histogram

```scala mdoc
enum Route derives LabelCodec:
  case Home, Checkout

object RequestDuration
    extends HistogramDef[Double](
      "http.server.duration",
      Buckets.unsafeFrom(SecondsKind)(0.05, 0.1, 0.3, 1.0),
      description = Some("Duration of HTTP requests")
    ):
  val route = label[Route]("route")

RequestDuration.bounds
RequestDuration.effectiveUnit
```

`HistogramDef(name, buckets, description, unit)` takes its kind from `buckets.kind`. As with counters, an explicit
`unit` overrides the kind's.

`HistogramDef` is an abstract class you extend, so it can't validate in a `from`: that is why it takes an already
validated `Buckets`. Duplicate label keys are reported by `validate`, as for counters.

## 3. Cardinality

Each label set exports one series per bucket, the `+Inf` bucket, `_sum` and `_count`:

```scala mdoc
RequestDuration.maxLabelSets   // route absent, Home or Checkout
RequestDuration.maxSeries      // 3 * (4 bounds + 3)
```

Every boundary you add costs one series per label set.

## 4. Record

Create the instrument with any `HistogramAlgebra[F]` and `record` observations. Here the testkit's
`TestHistogramAlgebra`, over a recorder that collects the samples, shows the Prometheus-style series an observation
updates:

```scala mdoc:silent
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import oac4s.alerts.testkit.{MetricRecorder, TestHistogramAlgebra}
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

val hal = TestHistogramAlgebra[IO](recorder)
val h   = hal.unsafeHistogram(RequestDuration).unsafeRunSync()
```

An observation of 0.2s falls into the 0.3 and 1 buckets and `+Inf` (buckets are cumulative), and updates `_sum`
and `_count`:

```scala mdoc
run(hal.record(h, 0.2, RequestDuration.route := Route.Checkout))
```

`record(histogram, value, labels*)` takes any value with an `Accepts[A, B]` instance, like counter `add`, so `Int`
literals and quantities in other units work. Labels of other metrics don't compile:

```scala mdoc:silent
object PayloadSize extends HistogramDef[Double]("http.payload.size", Buckets.unsafeFrom(ValueKind.DoubleKind)(1024, 65536)):
  val route = label[Route]("route")
```

```scala mdoc:fail
hal.record(h, 0.2, PayloadSize.route := Route.Home)
```

The testkit rejects `NaN` observations.

## 5. `HistogramAlgebra`

`HistogramAlgebra[F]` mirrors [`CounterAlgebra`](/metrics/counters#_8-counteralgebra):

| Member | |
|--------|---|
| `type Histogram[M, A]` | Backend instrument for metric `M`, nominal in `M` |
| `histogram` / `unsafeHistogram` | `Either[String, F[Histogram[...]]]` after `validate`, or throw |
| `record` | Record one observation |
| `createHistogram`, `recordValue` | Protected hooks a backend implements |
| `HistogramAlgebra.Aux[F, H]` | A `HistogramAlgebra[F]` whose histogram type is known to be `H` |

Implementations: `Otel4sHistogramAlgebra` (uses the definition's explicit boundaries, see
[otel4s backend](/metrics/otel4s)), `TestHistogramAlgebra` and `withScope` for
[contextual labels](/metrics/contextual-labels).

## 6. Buckets and alerts

Bucket choice decides how precise histogram alerts can be (see [Signals](/alerts/signals)):

- `Signal.quantile(h)(0.99, filter)` is interpolated within buckets, as Prometheus' `histogram_quantile` does. Its
  accuracy depends on how close the boundaries are around the quantile you alert on.
- `Signal.fractionAbove(h)(bound, filter)` is exact, and `bound` must be one of the boundaries. It is the better fit
  for SLO-style alerts ("more than 1% slower than 300ms"), so put your SLO thresholds on bucket boundaries.
- `Signal.max(h)(filter)` on Prometheus classic histograms takes bucket bounds as thresholds with
  `Comparator.Above` (see [Grouping and missing data](/alerts/grouping-missing-data)).
- `Signal.mean`, `Signal.count` and `Signal.sum` use `_sum` and `_count`, which don't depend on buckets.

Measures and fractions have no value without observations in the window, so they never fire on idle traffic.
