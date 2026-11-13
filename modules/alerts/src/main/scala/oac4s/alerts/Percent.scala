package oac4s.alerts

import scala.compiletime.error

/** A whole percentage in `[0, 100]`. Use it for ratio thresholds so they can't be mixed up with fractions
  * (`0.05` vs `5`) or set outside the valid range.
  */
opaque type Percent = Int

object Percent:
  val Min: Percent = 0
  val Max: Percent = 100

  /** Checked at compile time; works with literals only: `Percent(5)`. Use [[from]] for runtime values. */
  inline def apply(inline value: Int): Percent =
    inline if value < 0 || value > 100 then error("Percent must be between 0 and 100")
    else value

  /** Checked at runtime. */
  def from(value: Int): Either[String, Percent] =
    Either.cond(value >= 0 && value <= 100, value, s"Percent must be between 0 and 100, got $value")

  extension (p: Percent)
    def value: Int        = p
    /** The percentage as a fraction in `[0, 1]`, e.g. `Percent(5).fraction == 0.05`. */
    def fraction: Double  = p / 100.0

  given Ordering[Percent] = Ordering.Int
