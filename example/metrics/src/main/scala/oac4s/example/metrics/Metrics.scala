package oac4s.example.metrics

import _root_.squants.energy.{Kilowatts, Power}
import _root_.squants.time.{Milliseconds, Seconds, Time}
import oac4s.{Buckets, CounterDef, HistogramDef, LabelCodec, StringValued, ValueKind}
import oac4s.squants.SquantsKinds

/** The example server's endpoints. */
enum Route(val labelValue: String) extends StringValued derives LabelCodec:
  case Generator extends Route("/generator")
  case Mails     extends Route("/mails")

enum Status(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok    extends Status("ok")
  case Error extends Status("error")

enum Generator(val labelValue: String) extends StringValued derives LabelCodec:
  case North extends Generator("north")
  case South extends Generator("south")

enum Mailbox(val labelValue: String) extends StringValued derives LabelCodec:
  case Inbox   extends Mailbox("inbox")
  case Support extends Mailbox("support")

/** HTTP server request latency, recorded in seconds. */
object HttpRequestDuration
    extends HistogramDef[Time](
      "http.server.request.duration",
      Buckets.unsafeFrom(SquantsKinds.double(Seconds, "s"))(Milliseconds(5), Milliseconds(25), Milliseconds(100), Milliseconds(250), Milliseconds(500), Seconds(1), Seconds(2)),
      Some("Duration of HTTP server requests")
    ):
  val route  = label[Route]("route")
  val status = label[Status]("status")

/** Power output of a generator, recorded in kilowatts. */
object GeneratorPower
    extends HistogramDef[Power](
      "generator.power",
      Buckets.unsafeFrom(SquantsKinds.double(Kilowatts, "kW"))(Kilowatts(10), Kilowatts(25), Kilowatts(50), Kilowatts(75), Kilowatts(100), Kilowatts(110)),
      Some("Power output of a generator")
    ):
  val generator = label[Generator]("generator")

/** Mails received but not yet processed. */
object UnprocessedMails
    extends CounterDef[Long]("mail.unprocessed", ValueKind.LongKind, Some("Mails received but not yet processed")):
  val mailbox = label[Mailbox]("mailbox")
