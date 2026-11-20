package oac4s

/** Records the current value of gauges. The gauge counterpart of [[CounterAlgebra]]. */
trait GaugeAlgebra[F[_]]:
  /** Backend instrument for the metric `M` (the singleton type of its [[GaugeDef]]). Backends must make this a
    * nominal type (not an alias ignoring `M`) so labels of other metrics are rejected.
    */
  type Gauge[M, A]
  type GaugeValue[A]

  protected def GaugeValues: Primitives[GaugeValue]

  /** Creates the runtime instrument for a pure [[GaugeDef]], or `Left` if the definition is invalid (see
    * [[MetricDef.validate]]). Validation is pure, so it happens before (and without) running `F`.
    */
  final def gauge[A](definition: GaugeDef[A]): Either[String, F[Gauge[definition.type, A]]] =
    definition.validate.map(_ => createGauge(definition))

  /** Like [[gauge]], but throws `IllegalArgumentException` on an invalid definition. */
  final def unsafeGauge[A](definition: GaugeDef[A]): F[Gauge[definition.type, A]] =
    gauge(definition).fold(e => throw IllegalArgumentException(e), identity)

  /** Backend hook behind [[gauge]]: creates the instrument for an already validated definition. */
  protected def createGauge[A](definition: GaugeDef[A]): F[Gauge[definition.type, A]]

  /** Sets the gauge's value for the given label set; only labels declared on the gauge's own definition are
    * accepted. `value` is converted to `A` first via [[Accepts]].
    */
  final def record[M, A, B](gauge: Gauge[M, A], value: B, labels: LabelValue[M]*)(using accepts: Accepts[A, B]): F[Unit] =
    recordValue(gauge, accepts(value), labels*)

  /** Backend hook behind [[record]]: records a value already in the gauge's own type. */
  protected def recordValue[M, A](gauge: Gauge[M, A], value: A, labels: LabelValue[M]*): F[Unit]

object GaugeAlgebra:
  /** A [[GaugeAlgebra]] whose gauge type is known to be `G`. */
  type Aux[F[_], G[_, _]] = GaugeAlgebra[F] { type Gauge[M, A] = G[M, A] }
