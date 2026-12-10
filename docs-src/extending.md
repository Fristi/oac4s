# Extending oac4s

oac4s separates *what* is measured from *where* it goes. Every backend is an implementation of a small interface,
so adding one doesn't touch your metric, alert or dashboard definitions.

| You want                     | Implement                                                                 |
|------------------------------|---------------------------------------------------------------------------|
| A new metrics backend        | `CounterAlgebra[F]`, `HistogramAlgebra[F]`, `GaugeAlgebra[F]`, `UpDownCounterAlgebra[F]` |
| A new alert target           | `AlertRenderer[Out]`                                                      |
| A new dashboard target       | `DashboardRenderer[Out]`                                                  |
| Proof an alert target agrees | `AlertBackend`, then extend `AlertConformanceSuite`                       |
| Ambient labels for an effect | `LabelScope[F]` (see [Contextual labels](/metrics/contextual-labels))     |

## A metrics backend

Each algebra has two abstract types and two hooks. Validation (`counter` / `unsafeCounter`) and value conversion
(`add` with `Accepts`, `inc` with `Numeric`) are `final` in the trait, so every backend behaves the same.

- `type Counter[M, A]`: the instrument for metric `M`. It **must be nominal** (a class with `M` as a type
  parameter, not an alias that ignores `M`), otherwise labels of other metrics would be accepted.
- `type CounterValue[A]` and `CounterValues: Primitives[CounterValue]`: the backend's evidence for `Long` and
  `Double` (otel4s needs a `MeasurementValue[A]`). `definition.kind.select(CounterValues)` turns a metric's
  `ValueKind` into that evidence, including kinds built with `contramap`.
- `createCounter(definition)`: create the instrument for an already validated definition. Use
  `definition.name`, `definition.description` and `definition.effectiveUnit`.
- `addValue(counter, value, labels*)`: record a value in the counter's own type. `LabelValue` has `key` and `value`.

A backend that prints every increment:

```scala mdoc:silent
import cats.effect.IO
import oac4s.*

final class PrintCounter[M, A](val definition: CounterDef[A])

final class PrintCounterAlgebra extends CounterAlgebra[IO]:
  type Counter[M, A]   = PrintCounter[M, A]
  type CounterValue[A] = Unit

  protected val CounterValues: Primitives[[A] =>> Unit] = new:
    def long: Unit                                 = ()
    def double: Unit                               = ()
    def contramap[A, B](fa: Unit)(f: B => A): Unit = ()

  protected def createCounter[A](definition: CounterDef[A]): IO[Counter[definition.type, A]] =
    IO.pure(PrintCounter[definition.type, A](definition))

  protected def addValue[M, A](counter: Counter[M, A], value: A, labels: LabelValue[M]*): IO[Unit] =
    val tags = labels.map(l => s"${l.key}=${l.value}").mkString(",")
    IO.println(s"${counter.definition.name}{$tags} += ${counter.definition.kind.toDouble(value)}")
```

```scala mdoc
import cats.effect.unsafe.implicits.global

enum Route derives LabelCodec:
  case Home, Search

object Requests extends CounterDef[Long]("http.requests", ValueKind.LongKind):
  val route = label[Route]("route")

val alg = PrintCounterAlgebra()
alg.unsafeCounter(Requests).flatMap(c => alg.inc(c, Requests.route := Route.Home)).unsafeRunSync()
```

The same backend gets contextual labels for free: `withScope` from the `context` module decorates any algebra. Use
`Otel4sCounterAlgebra` (`modules/otel4s`) and `TestCounterAlgebra` (`modules/alerts-testkit`) as references for the
other three algebras.

## An alert target

```scala
trait AlertRenderer[Out]:
  def render(group: String, alerts: List[Alert]): Out
```

`Out` is whatever the target consumes: Grafana renders an SDK `RuleGroup`, Datadog an
`Either[List[String], List[DatadogAlert]]` because some alerts can't be expressed there. Pattern match on the
`Alert` cases and compile each `Signal` and `Filter` to the target's query language. `modules/promql` is the model
for a query compiler; reuse it if the target speaks PromQL.

Return `Left` (or a validation error at construction, like `GrafanaAlertRenderer.from`) for anything the target
can't express faithfully, rather than approximating it.

## A dashboard target

```scala
trait DashboardRenderer[Out]:
  def render(dashboard: Dashboard): Out
```

A `Dashboard` is already validated (every widget's metric has every variable's label, unless ignored), so a renderer
only maps `Row`s, `Widget`s, `Series` and `Variable`s. See `GrafanaDashboardRenderer` in
`modules/dashboards-grafana`.

## Proving it agrees

Rendering is only half of the contract: a rule must also fire when the testkit says it fires. The
`alerts-conformance` module runs the same scenarios against any backend:

```scala
class MyBackendConformanceSuite extends AlertConformanceSuite:
  def backend = Resource.pure(MyBackend)                 // Resource[IO, AlertBackend]
  override def gaps = Map(Feature.X -> "not supported")  // shown as ignored tests
```

An `AlertBackend` opens a `Session` per scenario. The session exposes the four algebras to emit through, and
`flush`, `advance`, `observe`, `value` and `values` to drive and inspect it; `settle` and `pollEvery` tell the suite
how long a real backend needs to catch up. See [Conformance](/testing/conformance).
