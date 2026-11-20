# AGENTS.md

## Coding guidelines

### Validation: return `Either`, don't `require`

Don't use `require` (or throw) to validate input. Report invalid input as `Either[String, A]`:

- Make the constructor `private` and validate in a companion `from` that returns `Either[String, A]`.
- Add `unsafeFrom` with the same parameters for callers that know the input is valid (tests, static
  definitions). It throws `IllegalArgumentException` with the `Left` message:

```scala
final case class Port private (value: Int)

object Port:
  def from(value: Int): Either[String, Port] =
    Either.cond(value > 0 && value < 65536, new Port(value), s"port must be in 1..65535, got $value")

  /** Like [[from]], but throws `IllegalArgumentException` on invalid input. */
  def unsafeFrom(value: Int): Port =
    from(value).fold(e => throw IllegalArgumentException(e), identity)
```

- Functions that can fail on their input return `Either[String, A]` too; add an `unsafe` variant (e.g.
  `PromQLSignal.signal` / `unsafeSignal`) only where callers guarantee valid input.
- Abstract classes that users extend (e.g. `HistogramDef`) can't have a `from`: take an already validated value
  instead (e.g. `Buckets.from`).

Where no error value can be returned (e.g. `MetricDef.label` declaring a `val` in an object body), record the problem
and report it later as an `Either` (`MetricDef.validate`, checked by `CounterAlgebra.counter`). The only remaining
exception is a `derives` clause; document the throw there.
