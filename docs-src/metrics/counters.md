# Counters and labels

A `CounterDef` is a pure description of a monotonic counter: its name, value kind, optional description and unit,
and its labels. The same value creates the runtime instrument and declares alerts and dashboard widgets on it.

```scala
libraryDependencies += "oac4s" %% "core" % "@VERSION@"
```

## 1. Define the label values

Label values come from closed sets. Derive a `LabelCodec` on an enum (or a sealed hierarchy) whose cases are all
singletons. Each case is encoded by its name:

```scala mdoc
import oac4s.*

enum Handler derives LabelCodec:
  case InvoiceEventHandler, RefundEventHandler

summon[LabelCodec[Handler]].encodedValues
```

Mix in `StringValued` to choose the exact string each case is emitted and matched as:

```scala mdoc
enum Outcome(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok     extends Outcome("ok")
  case Failed extends Outcome("failed")

summon[LabelCodec[Outcome]].encodedValues
```

A case with parameters would allow unbounded values, so derivation fails to compile:

```scala mdoc:fail
enum Code derives LabelCodec:
  case Ok
  case Other(code: Int)
```

Encoded values must be unique. Two `StringValued` cases with the same `labelValue` throw an
`IllegalArgumentException` when the codec is created: a `derives` clause has no way to return an error value.

`Boolean` has a closed codec too, encoded as `"false"` and `"true"`:

```scala mdoc
summon[LabelCodec[Boolean]].encodedValues
```

`LabelCodec` is sealed: these derived codecs, `Boolean` and the open `String` codec (below) are the only ones.

## 2. Define the counter

Extend `CounterDef[A]` with an object and declare each label as a `val` with `label[V](key)`:

```scala mdoc
object WebhookHandlerResult
    extends CounterDef[Long](
      "billing_service.webhook_handler_result",
      ValueKind.LongKind,
      description = Some("Webhook handler invocations by outcome")
    ):
  val handler  = label[Handler]("handler")
  val outcome  = label[Outcome]("outcome")
  val cacheHit = label[Boolean]("cache_hit")

WebhookHandlerResult.labels
```

The constructor takes:

| Parameter     | Meaning |
|---------------|---------|
| `name`        | OpenTelemetry metric name, e.g. `billing_service.webhook_handler_result` |
| `kind`        | `ValueKind[A]`: `ValueKind.LongKind`, `ValueKind.DoubleKind` or a typed kind (see [Typed values](/metrics/typed-values)) |
| `description` | `Option[String]`, exported as the instrument description |
| `unit`        | `Option[String]`, a UCUM unit; overrides the unit carried by `kind` |

## 3. Cardinality: `maxSeries`

Each label is either absent or one of its values, so `maxSeries` is the product of `values + 1` over all labels.
`Handler` and `Outcome` have 2 values, `Boolean` has 2, so the bound is `3 * 3 * 3`:

```scala mdoc
WebhookHandlerResult.maxLabelSets
WebhookHandlerResult.maxSeries
```

For a counter `maxSeries` equals `maxLabelSets`. Histograms multiply it by their bucket series (see
[Histograms](/metrics/histograms)).

## 4. Open labels

Some values are only known at runtime, such as JVM memory pool or GC names. `label[String]` opts into an open
label. Values are recorded as is, and the metric has no upper bound any more:

```scala mdoc
object GcCollections extends CounterDef[Long]("jvm.gc.collections", ValueKind.LongKind):
  val gcName = label[String]("jvm.gc.name")

GcCollections.gcName.codec.isOpen
GcCollections.maxSeries
```

Keep open labels low-cardinality. Alerts grouped by an open label only know the groups they observed, so
`ShowNoData`, `NotifyNoData` and `orZero` need closed labels (see
[Grouping and missing data](/alerts/grouping-missing-data)).

## 5. Labels are scoped to their metric

`label` returns a `Label[this.type, V]`: its phantom type is the singleton type of the metric that declared it.
`label := value` gives a `LabelValue[M]` for the same metric, and the algebras only accept `LabelValue`s of the
instrument's own metric.

To try it, create counters with the in-memory `TestCounterAlgebra` from the testkit, over a recorder that collects
the samples. `run` runs a program and returns what it recorded:

```scala mdoc:silent
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import oac4s.alerts.testkit.{MetricRecorder, TestCounterAlgebra}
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

val alg = TestCounterAlgebra[IO](recorder)
val ctr = alg.unsafeCounter(WebhookHandlerResult).unsafeRunSync()
```

Labels of the counter's own definition are accepted:

```scala mdoc
run(alg.add(ctr, 3L,
  WebhookHandlerResult.handler := Handler.InvoiceEventHandler,
  WebhookHandlerResult.outcome := Outcome.Ok
))
```

A label of another metric, even with the same key and value type, does not compile:

```scala mdoc:silent
object RefundResult extends CounterDef[Long]("billing_service.refund_result", ValueKind.LongKind):
  val outcome = label[Outcome]("outcome")
```

```scala mdoc:fail
alg.inc(ctr, RefundResult.outcome := Outcome.Ok)
```

Neither do raw strings or pairs, and values outside the label's type:

```scala mdoc:fail
alg.inc(ctr, "outcome" -> "ok")
```

```scala mdoc:fail
alg.inc(ctr, WebhookHandlerResult.outcome := "ok")
```

The same holds for alert filters: `RefundResult.outcome === Outcome.Failed` is a `Filter[RefundResult.type]` and
can't filter a signal on `WebhookHandlerResult` (see [Signals](/alerts/signals)).

## 6. Validation: `counter` vs `unsafeCounter`

Labels are `val`s in the object body, which can't return an error. A label key declared twice is recorded and
reported by `MetricDef.validate`:

```scala mdoc
object Clash extends CounterDef[Long]("clash", ValueKind.LongKind):
  val a = label[Handler]("handler")
  val b = label[Outcome]("handler")

Clash.validate
Clash.labels.map(_.key)
WebhookHandlerResult.validate
```

Only the first declaration is registered. Every algebra checks `validate` before it creates an instrument:

- `counter(definition)` returns `Either[String, F[Counter[...]]]`. Validation is pure, so the `Left` comes before
  (and without) running `F`.
- `unsafeCounter(definition)` returns `F[Counter[...]]` and throws `IllegalArgumentException` with the `Left`
  message. Use it for statically known definitions and in tests.

```scala mdoc
alg.counter(Clash)
alg.counter(WebhookHandlerResult).isRight
```

In an application, turn the `Left` into a failed effect at startup:

```scala mdoc:compile-only
def orFail[A](created: Either[String, IO[A]]): IO[A] =
  created.fold(e => IO.raiseError(IllegalArgumentException(e)), identity)

val created = orFail(alg.counter(WebhookHandlerResult))
```

## 7. Recording: `add` and `inc`

```scala mdoc
run(alg.inc(ctr, WebhookHandlerResult.handler := Handler.RefundEventHandler))
run(alg.add(ctr, 2))
```

- `add(counter, value, labels*)` takes any value with an `Accepts[A, B]` instance and converts it to the counter's
  type `A`. Core covers `A` itself, its subtypes and `Int` literals into `Long` / `Double` counters, which is why
  `add(ctr, 2)` compiles. Typed kinds add more (see [Typed values](/metrics/typed-values)).
- `inc(counter, labels*)` adds one and needs a `Numeric[A]`. For typed kinds without one, use `add` with an
  explicit quantity.
- Labels are optional and can be given in any order. Labels you leave out are absent on the recorded series.

Counters are monotonic. The testkit fails on a negative or `NaN` increment; otel4s follows the OpenTelemetry SDK.

## 8. `CounterAlgebra`

`CounterAlgebra[F]` is the interface every backend implements:

| Member | |
|--------|---|
| `type Counter[M, A]` | Backend instrument for metric `M`. Nominal in `M`, so foreign labels are rejected |
| `counter` / `unsafeCounter` | Validate the definition and create the instrument |
| `add` / `inc` | Record a value |
| `createCounter`, `addValue` | Protected hooks a backend implements |
| `CounterAlgebra.Aux[F, C]` | A `CounterAlgebra[F]` whose counter type is known to be `C` |

Implementations: `Otel4sCounterAlgebra` ([otel4s backend](/metrics/otel4s)), `TestCounterAlgebra`
([testkit](/testing/testkit)) and `ContextualCounterAlgebra` from `withScope`
([contextual labels](/metrics/contextual-labels)). To write your own, see [Extending](/extending).

Write code against the trait to stay backend-neutral. The counter type is path-dependent on the algebra:

```scala mdoc:compile-only
def recordResult(alg: CounterAlgebra[IO])(c: alg.Counter[WebhookHandlerResult.type, Long], ok: Boolean): IO[Unit] =
  alg.inc(c, WebhookHandlerResult.outcome := (if ok then Outcome.Ok else Outcome.Failed))
```

## Next steps

- [Histograms](/metrics/histograms), [Gauges and up-down counters](/metrics/gauges)
- [Defining alerts](/alerts/defining-alerts) on the same definition
