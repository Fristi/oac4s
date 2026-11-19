package oac4s.alerts.conformance.scenarios

import oac4s.{LabelCodec, StringValued}

/** Label value sets shared by the scenario metrics. */
enum Result(val labelValue: String) extends StringValued derives LabelCodec:
  case Ok     extends Result("ok")
  case Failed extends Result("failed")

enum Kind derives LabelCodec:
  case Fatal, Transient

enum Handler derives LabelCodec:
  case Invoice, Refund

enum Region derives LabelCodec:
  case Eu, Us, Apac
