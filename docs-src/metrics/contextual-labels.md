# Contextual labels

Some dimensions depend on *where* a metric is recorded rather than *what* is recorded: the tenant, region or entry
point. They are set once, higher up (e.g. in middleware), and every metric recorded below picks them up.

Declaring the dimension is a definition concern (`core`). Filling it from the fiber's scope is a separate, opt-in
runtime concern (`context` plus an effect module):

```scala
libraryDependencies += "oac4s" %% "context"    % "@VERSION@"   // LabelScope, ContextLabels, the decorators
libraryDependencies += "oac4s" %% "catseffect" % "@VERSION@"   // IOLocalLabelScope, withScope
libraryDependencies += "oac4s" %% "catsmtl"    % "@VERSION@"   // LocalLabelScope.fromLocal, withScope
```

`catseffect` and `catsmtl` both depend on `context`.

## 1. Declare a shared key

A `LabelKey[V]` is a label dimension shared by several metrics. Each metric that has it declares `label(key)`:

```scala mdoc
import oac4s.*

enum Tenant derives LabelCodec:
  case Acme, Globex

enum Route derives LabelCodec:
  case Home, Checkout

val TenantKey = LabelKey[Tenant]("tenant")

object Requests extends CounterDef[Long]("http.requests", ValueKind.LongKind):
  val route  = label[Route]("route")
  val tenant = label(TenantKey)

object Errors extends CounterDef[Long]("http.errors", ValueKind.LongKind):
  val tenant = label(TenantKey)

Requests.tenant.shared
Requests.maxSeries
```

`label(key)` returns an ordinary metric-scoped `Label`: it counts in `maxSeries`, can be passed explicitly and used in
alert filters (`Requests.tenant === Tenant.Acme`). It also remembers the key it was declared from, which is how the
scope finds it.

- Keys are compared by identity. Two `LabelKey[Tenant]("tenant")` values are different keys; define each key once
  and share the `val`.
- A key's codec can be open: `LabelKey[String]("env")`.
- A key whose name clashes with another label of the same metric is a duplicate label, reported by `validate`:

```scala mdoc
object Clash extends CounterDef[Long]("clash", ValueKind.LongKind):
  val a = label[Tenant]("tenant")
  val b = label(TenantKey)

Clash.validate
```

Shared keys also drive dashboard variables and cross-metric `groupBy` (see [Dashboards](/dashboards/dashboards) and
[Composite signals](/alerts/composite-signals)).

## 2. Put values in scope

`import oac4s.context.*` adds `:=` on keys, giving a `ContextValue`. A `LabelScope[F]` holds the values of the
current fiber:

| `LabelScope[F]` | |
|---|---|
| `scoped(values*)(fa)` | Runs `fa` with `values` added to the current scope; the outer scope is unaffected |
| `withCurrent(f)` | Reads the current `ContextLabels` and continues with `f` |

`ContextLabels` is the immutable set of values in scope: `ContextLabels.empty`, `++(values*)` (the inner value wins
on a repeated key), `get(key)`, `labelsFor(definition)` and `toMap` for debugging.

## 3. cats-effect: `IOLocalLabelScope`

`IOLocalLabelScope.create` makes a scope backed by a fresh `IOLocal`. `IOLocalLabelScope.fromIOLocal(local)` wraps
an `IOLocal[ContextLabels]` you already have. `withScope(scope)` decorates any counter, histogram, gauge or up-down
counter algebra so that labels declared from a shared key are filled in when recording:

```scala mdoc:silent
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import oac4s.alerts.testkit.{MetricRecorder, TestCounterAlgebra}
import oac4s.context.*
import oac4s.catseffect.*
import scala.concurrent.duration.*

val samples = collection.mutable.ListBuffer.empty[String]

val recorder: MetricRecorder[IO] = new:
  def now: IO[FiniteDuration] = IO.pure(Duration.Zero)
  def record(metric: String, labels: Map[String, String], delta: Double): IO[Unit] =
    IO(samples.synchronized(samples += s"$metric $labels"))
  def set(metric: String, labels: Map[String, String], value: Double): IO[Unit] =
    IO(samples.synchronized(samples += s"$metric $labels"))

def run(io: IO[Unit]): List[String] =
  samples.clear()
  io.unsafeRunSync()
  samples.toList

val scope = IOLocalLabelScope.create.unsafeRunSync()
val alg   = TestCounterAlgebra[IO](recorder).withScope(scope)
val reqs  = alg.unsafeCounter(Requests).unsafeRunSync()
```

Inside `scoped`, the tenant is attached; outside, it is omitted:

```scala mdoc
run(for
  _ <- scope.scoped(TenantKey := Tenant.Acme)(alg.inc(reqs, Requests.route := Route.Home))
  _ <- alg.inc(reqs, Requests.route := Route.Home)
yield ())
```

A value passed explicitly wins over the scope:

```scala mdoc
run(scope.scoped(TenantKey := Tenant.Acme)(alg.inc(reqs, Requests.tenant := Tenant.Globex)))
```

Only metrics that declared a key pick it up. Keys in scope that the metric didn't declare with `label(key)` are
ignored, also when it has a plain label of the same name.

In production, wrap the otel4s algebras the same way (see [otel4s backend](/metrics/otel4s)):

```scala mdoc:compile-only
import org.typelevel.otel4s.metrics.Meter
import oac4s.otel4s.Otel4sCounterAlgebra

def program(meter: Meter[IO]): IO[Unit] =
  for
    scope <- IOLocalLabelScope.create
    alg    = Otel4sCounterAlgebra[IO](meter).withScope(scope)
    c     <- alg.unsafeCounter(Requests)
    _     <- scope.scoped(TenantKey := Tenant.Acme)(
               alg.inc(c, Requests.route := Route.Home))   // route=Home, tenant=Acme
  yield ()
```

## 4. Inheritance

The `IOLocal` scope follows fibers:

- Child fibers inherit their parent's scope at fork time.
- Nothing a fiber sets leaks back to its parent or siblings.
- Nested `scoped` calls add to the outer scope; the inner value wins on a repeated key.
- The outer scope is restored when the inner effect completes, fails or is canceled.

```scala mdoc
run(scope.scoped(TenantKey := Tenant.Acme) {
  for
    _ <- alg.inc(reqs).start.flatMap(_.join)                                          // inherited: Acme
    _ <- scope.scoped(TenantKey := Tenant.Globex)(alg.inc(reqs)).start.flatMap(_.join) // child's own: Globex
    _ <- alg.inc(reqs)                                                                // parent unaffected: Acme
  yield ()
})

run(scope.scoped(TenantKey := Tenant.Acme)(IO.raiseError(new Exception("boom"))).attempt *> alg.inc(reqs))
```

## 5. cats-mtl: `LocalLabelScope.fromLocal`

For tagless-final code, `LocalLabelScope.fromLocal[F]` builds a scope from a cats-mtl `Local[F, ContextLabels]`
(and a `FlatMap[F]`), e.g. `Kleisli[IO, ContextLabels, *]`, or an `IOLocal`-based `Local`. `scoped` is
`Local.local`, so the scope follows whatever the `Local` instance does. The `oac4s.catsmtl` package has its own
`withScope`:

```scala mdoc:silent
import cats.data.Kleisli
import oac4s.catsmtl.{LocalLabelScope, withScope as withLocalScope}

type App[A] = Kleisli[IO, ContextLabels, A]

val appRecorder: MetricRecorder[App] = new:
  def now: App[FiniteDuration] = Kleisli.liftF(recorder.now)
  def record(metric: String, labels: Map[String, String], delta: Double): App[Unit] =
    Kleisli.liftF(recorder.record(metric, labels, delta))
  def set(metric: String, labels: Map[String, String], value: Double): App[Unit] =
    Kleisli.liftF(recorder.set(metric, labels, value))

val appScope = LocalLabelScope.fromLocal[App]
val appAlg   = TestCounterAlgebra[App](appRecorder).withLocalScope(appScope)

val appProgram: App[Unit] =
  for
    c <- appAlg.unsafeCounter(Errors)
    _ <- appAlg.inc(c)
    _ <- appScope.scoped(TenantKey := Tenant.Globex)(appAlg.inc(c))
  yield ()
```

```scala mdoc
run(appProgram.run(ContextLabels.empty))
run(appProgram.run(ContextLabels.empty ++ (TenantKey := Tenant.Acme)))
```

The second run starts with `tenant=Acme` in the environment; `scoped` overrides it for the inner call.

## 6. How it works

`withScope` returns a `ContextualCounterAlgebra` (or `ContextualHistogramAlgebra`, `ContextualGaugeAlgebra`,
`ContextualUpDownCounterAlgebra`) from the `context` module. It delegates instrument creation to the wrapped
algebra and, on every record, reads the scope with `withCurrent`, takes the metric's shared labels that have a value
in scope, drops those passed explicitly, and appends the explicit ones. Its instruments are still nominal in the
metric, so labels of other metrics are rejected as before.

The decorators take `mapF` (a `Functor.map`) as a function, which keeps `context` free of a cats dependency. The
effect modules' `withScope` fill it in. To support another effect system, implement `LabelScope[F]` (see
[Extending](/extending)).
