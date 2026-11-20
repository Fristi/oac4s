package oac4s.alerts.datadog

import io.circe.Json
import io.circe.parser.parse
import oac4s.alerts.*
import oac4s.filter.*
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

class DatadogMonitorRendererSuite extends munit.FunSuite:
  import Fixtures.*

  private val renderer = DatadogMonitorRenderer(tags = List("service:billing"))
  private def q(a: Alert)  = DatadogQuery.query(a).fold(e => fail(e), identity)
  private def json(s: String): Json = parse(s).fold(throw _, identity)

  test("counter queries: counts default to zero, ratios divide counts, tags are normalised"):
    assertEquals(
      q(errors),
      "sum(last_1h):default_zero(sum:billing.webhook_result{outcome:failed AND handler IN (invoiceeventhandler,refundeventhandler)}.as_count()) > 5"
    )
    assertEquals(
      q(failureRate),
      "sum(last_15m):sum:billing.webhook_result{handler:invoiceeventhandler AND outcome:failed}.as_count() / " +
        "sum:billing.webhook_result{handler:invoiceeventhandler}.as_count() > 0.05"
    )

  test("histogram queries: percentiles, threshold counts, mean and observation counts"):
    assertEquals(q(p99), "percentile(last_5m):p99:billing.webhook_duration{handler:invoiceeventhandler} > 2")
    assertEquals(
      q(slow),
      "sum(last_5m):count(v: v>0.3):billing.webhook_duration{*}.as_count() / count:billing.webhook_duration{*}.as_count() > 0.1"
    )
    assertEquals(
      q(mean),
      "sum(last_10m):sum:billing.webhook_duration{*}.as_count() / count:billing.webhook_duration{*}.as_count() > 1"
    )
    assertEquals(q(idle), "sum(last_30m):default_zero(count:billing.webhook_duration{*}.as_count()) < 1")

  test("one monitor per alert with both thresholds and tags"):
    val rendered = renderer.render("billing", List(errors, p99)).fold(e => fail(e.mkString), identity)
    assertEquals(rendered.map(_.gate), List(None, None))
    val m = json(DatadogMonitorRenderer.toJson(rendered(1).signal)).hcursor
    assertEquals(m.downField("type").as[String], Right("query alert"))
    assertEquals(m.downField("name").as[String], Right("[p99] p99 latency"))
    assertEquals(m.downField("query").as[String], Right(q(p99)))
    assertEquals(m.downField("options").downField("thresholds").downField("critical").as[Double], Right(2.0))
    assertEquals(m.downField("options").downField("thresholds").downField("warning").as[Double], Right(0.5))
    assertEquals(m.downField("options").downField("on_missing_data").as[String], Right("resolve"))
    assertEquals(m.downField("tags").as[List[String]], Right(List("alert_id:p99", "alert_group:billing", "service:billing")))
    assertEquals(
      rendered(0).signal.getTags.asScala.toList,
      List("alert_id:errors", "alert_group:billing", "team:billing", "service:billing")
    )
    assertEquals(rendered(0).composite(1L, 2L), None)

  test("minEvents: silent signal and gate monitors, plus a composite created from their ids"):
    val a = renderer.alert("billing", failureRate).fold(e => fail(e), identity)
    assertEquals(a.signal.getName, "[failure-rate] Invoice failure rate (signal)")
    assertEquals(
      a.gate.map(_.getQuery),
      Some("sum(last_15m):sum:billing.webhook_result{handler:invoiceeventhandler}.as_count() >= 20")
    )
    val c = a.composite(11L, 12L).get
    assertEquals(c.getType.getValue, "composite")
    assertEquals(c.getQuery, "11 && 12")
    assertEquals(c.getMessage, "Invoice failure rate")
    assertEquals(c.getName, "[failure-rate] Invoice failure rate")
    // building a composite doesn't change later ones
    assertEquals(a.composite(21L, 22L).get.getQuery, "21 && 22")
    assertEquals(renderer.alert("billing", mean).toOption.flatMap(_.gate).map(_.getQuery),
      Some("sum(last_10m):count:billing.webhook_duration{*}.as_count() >= 50"))

  test("alerts Datadog can't express are reported"):
    val p42 = Alert.Measure.unsafeFrom("p42", "", Signal.quantile(Latency)(0.42, Filter.All()), 5.minutes, critical = 1.0)
    val odd = Alert.Count.unsafeFrom("odd", "", Signal.count(Results)(Filter.All()), 90.seconds, critical = 1)
    val inverted = Alert.Count.unsafeFrom("inv", "", Signal.count(Results)(Filter.All()), 5.minutes, critical = 1, warning = Some(5))
    val errs = renderer.render("g", List(p42, odd, inverted, errors)).left.getOrElse(Nil)
    assertEquals(errs.size, 3, errs)
    assert(errs(0).contains("p42") && errs(0).contains("quantiles"), errs(0))
    assert(errs(1).contains("whole minutes"), errs(1))
    assert(errs(2).contains("warning threshold below"), errs(2))

  test("every fixture renders"):
    assertEquals(renderer.render("billing", all).map(_.size), Right(all.size))

  test("groupBy adds `by {...}` to every space aggregation"):
    val grouped = Alert.Ratio.unsafeFrom(
      "rate-by-handler", "failure rate per handler",
      Signal.ratio(Results)(base = Filter.All(), subset = Results.outcome === Outcome.Failed), 15.minutes,
      critical = Percent(5), minEvents = Some(20), groupBy = List(Results.handler)
    )
    assertEquals(
      q(grouped),
      "sum(last_15m):sum:billing.webhook_result{outcome:failed} by {handler}.as_count() / " +
        "sum:billing.webhook_result{*} by {handler}.as_count() > 0.05"
    )
    assertEquals(DatadogQuery.gate(grouped), Some(Right("sum(last_15m):sum:billing.webhook_result{*} by {handler}.as_count() >= 20")))

  test("max on a distribution is the exact max"):
    val slowest = Alert.Measure.unsafeFrom(
      "slowest", "slowest call", Signal.max(Latency)(Filter.All()), 30.minutes, critical = 1.0, groupBy = List(Latency.handler)
    )
    assertEquals(q(slowest), "max(last_30m):max:billing.webhook_duration{*} by {handler} > 1")

  test("onMissingData maps to on_missing_data; counts only default to zero under Default"):
    def count(o: OnMissingData) = Alert.Count.unsafeFrom(
      s"errors-$o", "errors", Signal.count(Results)(Results.outcome === Outcome.Failed), 1.hour, critical = 5, onMissingData = o
    )
    def option(a: Alert) =
      val m = renderer.render("g", List(a)).fold(e => fail(e.mkString), identity).head.signal
      json(DatadogMonitorRenderer.toJson(m)).hcursor.downField("options")
    assertEquals(OnMissingData.values.toList.map(o => option(count(o)).downField("on_missing_data").as[String].toOption),
      List(Some("default"), Some("show_no_data"), Some("show_and_notify_no_data"), Some("resolve")))
    assertEquals(option(count(OnMissingData.Resolve)).downField("notify_no_data").focus, None)
    assert(q(count(OnMissingData.Default)).contains("default_zero("))
    assertEquals(q(count(OnMissingData.NotifyNoData)), "sum(last_1h):sum:billing.webhook_result{outcome:failed}.as_count() > 5")

  test("composite queries: formulas over the leaves, timeshift, functions and per-unit scaling"):
    val failedQ = "sum:billing.webhook_result{outcome:failed}.as_count()"
    assertEquals(q(weekOverWeek), s"sum(last_1h):($failedQ / timeshift($failedQ, -604800)) > 2")
    assertEquals(
      q(failurePercent),
      s"sum(last_15m):clamp_max(((default_zero($failedQ) / sum:billing.webhook_result{*}.as_count()) * 100), 100) > 5"
    )
    assertEquals(
      q(bytesPerRequest),
      "sum(last_5m):(sum:billing.payload{*} by {handler}.as_count() / sum:billing.requests{*} by {handler}.as_count()) > 1000"
    )
    assertEquals(q(perMinute), "sum(last_5m):(sum:billing.webhook_result{*}.as_count() / 5) > 100")

  test("composite leaves that are formulas are parenthesised"):
    val s = Signal.const(1) - Signal.ratio(Results)(Filter.All(), Results.outcome === Outcome.Failed)
    assertEquals(
      DatadogQuery.signal(s, 5.minutes),
      Right("sum(last_5m):(1 - (sum:billing.webhook_result{outcome:failed}.as_count() / sum:billing.webhook_result{*}.as_count()))")
    )

  test("composites mixing time aggregations are rejected"):
    val mixed = Signal.count(Latency)(Filter.All()) + Signal.max(Latency)(Filter.All())
    val r     = DatadogQuery.signal(mixed, 5.minutes)
    assert(r.left.exists(_.contains("mixes sum, max")), r)
    val p = Signal.quantile(Latency)(0.99, Filter.All()) - Signal.quantile(Latency)(0.5, Filter.All())
    assertEquals(DatadogQuery.signal(p, 5.minutes), Right("percentile(last_5m):(p99:billing.webhook_duration{*} - p50:billing.webhook_duration{*})"))

  test("level queries: space aggregation, then the matching time aggregation; no gate"):
    assertEquals(q(deepQueue), "last(last_5m):sum:billing.queue_depth{*} by {handler} > 100")
    assertEquals(q(busyAvg), "avg(last_15m):sum:billing.in_flight{handler:invoiceeventhandler} > 20")
    assertEquals(q(idleWorkers), "min(last_10m):min:billing.in_flight{*} < 1")
    assertEquals(DatadogQuery.gate(deepQueue), None)
    val peak = Signal.maxOverTime(QueueDepth)(Filter.All()) / Signal.max(Latency)(Filter.All())
    assertEquals(
      DatadogQuery.signal(peak, 5.minutes),
      Right("max(last_5m):(max:billing.queue_depth{*} / max:billing.webhook_duration{*})")
    )
    assert(DatadogQuery.signal(Signal.last(QueueDepth)(Filter.All()) / Signal.count(Results)(Filter.All()), 5.minutes).isLeft)
