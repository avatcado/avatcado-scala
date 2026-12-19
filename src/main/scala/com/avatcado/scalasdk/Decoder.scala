package com.avatcado.scalasdk

import com.avatcado.core.{CoreException, WireResponse}
import java.net.URI
import java.time.Instant
import java.util.UUID
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

private[scalasdk] object Decoder:
  private def invalid(): Nothing = throw new IllegalArgumentException("Invalid response")

  private type Raw = java.util.Map[String, Object]

  private final class Fields(value: Raw):
    def has(key: String): Boolean = value.containsKey(key)
    def hasValue(key: String): Boolean = value.get(key) != null
    def text(key: String): String = value.get(key) match
      case s: String => s
      case _ => invalid()
    def id(key: String): String =
      val string = text(key)
      if string.isBlank then invalid() else string
    def optional(key: String): Option[String] = Option(value.get(key)).map(_ => text(key))
    def flag(key: String): Boolean = value.get(key) match
      case b: java.lang.Boolean => b.booleanValue
      case _ => invalid()
    def optionalFlag(key: String): Option[Boolean] = Option(value.get(key)).map(_ => flag(key))
    def count(key: String): Int = value.get(key) match
      case n: java.lang.Integer if n >= 0 => n.intValue
      case _ => invalid()
    def optionalCount(key: String): Option[Int] = Option(value.get(key)).map(_ => count(key))
    def decimal(key: String): BigDecimal = value.get(key) match
      case n: Number => BigDecimal(n.toString)
      case _ => invalid()
    def time(key: String): Instant = Instant.parse(text(key))
    def optionalTime(key: String): Option[Instant] = optional(key).map(Instant.parse)
    def uuid(key: String): UUID =
      val original = text(key)
      val parsed = UUID.fromString(original)
      if !parsed.toString.equalsIgnoreCase(original) then invalid()
      parsed
    def child(key: String): Fields = fields(value.get(key))
    def list[A](key: String)(read: Fields => A): Vector[A] = value.get(key) match
      case entries: java.util.List[?] => entries.asScala.iterator.map(entry => read(fields(entry))).toVector
      case _ => invalid()
    def headers: Map[String, String] = value.keySet.asScala.iterator.map(k => k -> text(k)).toMap
    def payload: Map[String, Json] = value.asScala.iterator.map((k, v) => k -> json(v)).toMap
    def requestId: String = id("request_id")
    def country: String =
      val code = id("country_code")
      if !code.matches("[A-Za-z]{2}") then invalid()
      code
    def mode: Option[String] = optional("mode").map {
      case "test" => "test"
      case _ => invalid()
    }
    def receiver: String =
      val url = id("url")
      val uri = URI.create(url)
      if !"https".equalsIgnoreCase(uri.getScheme) || uri.getHost == null ||
          uri.getUserInfo != null || uri.getFragment != null then invalid()
      url
    def statusCode(key: String): Option[Int] = optionalCount(key).map { status =>
      if status < 100 || status > 599 then invalid()
      status
    }
    def attempt: Int =
      val number = count("attempt_number")
      if number == 0 then invalid()
      number
    def sourceStatus: SourceStatus = id("source_status") match
      case "live" => SourceStatus.Live
      case "cached" => SourceStatus.Cached
      case "unavailable" => SourceStatus.Unavailable
      case "degraded" => SourceStatus.Degraded
      case "fallback" => SourceStatus.Fallback
      case unknown => SourceStatus.Unknown(unknown)
    def provenance(eori: Boolean = false): SourceStatus =
      id("source")
      val cached = flag("cached")
      val stale = flag("stale")
      if cached != hasValue("cached_at") || (stale && !cached) then invalid()
      sourceStatus match
        case SourceStatus.Live if cached => invalid()
        case SourceStatus.Cached if !cached || stale => invalid()
        case SourceStatus.Unavailable if !cached => invalid()
        case SourceStatus.Fallback if eori || cached => invalid()
        case SourceStatus.Degraded if eori || !cached => invalid()
        case status => status
    def statusOption: Option[SourceStatus] = Option.when(hasValue("source_status"))(sourceStatus)
    def company: Option[Company] =
      if !has("company") then invalid()
      Option.when(hasValue("company")) {
        val c = child("company")
        Company(c.text("name"), c.optional("address"))
      }

  private def fields(value: Any): Fields = value match
    case m: java.util.Map[?, ?] => Fields(m.asInstanceOf[Raw])
    case _ => invalid()

  private def json(value: Any): Json = value match
    case null => Json.Null
    case s: String => Json.Text(s)
    case b: Boolean => Json.Bool(b)
    case n: Number => Json.Number(BigDecimal(n.toString))
    case m: java.util.Map[?, ?] => Json.Obj(fields(m).payload)
    case a: java.util.List[?] => Json.Arr(a.asScala.iterator.map(json).toVector)
    case _ => invalid()

  def limits(value: com.avatcado.core.RateLimit): RateLimit =
    RateLimit(Option(value.limit).map(_.intValue), Option(value.remaining).map(_.intValue),
      Option(value.reset), Option(value.burstLimit).map(_.intValue), Option(value.burstRemaining).map(_.intValue),
      Option(value.retryAfter).map { delay =>
        try delay.toNanos.nanos
        catch case _: ArithmeticException => Long.MaxValue.nanos
      })

  def failure(error: CoreException): AvatcadoError =
    val f = Fields(error.error)
    val meta = Fields(error.meta)
    val validation = Option(error.meta.get("validation_id")).collect { case id: String if !id.isBlank => id }
    val basic = Problem(error.code, error.status, meta.optional("request_id"), validation,
      error.retryable, limits(error.rateLimit))
    val details =
      try
        basic.copy(
          message = f.optional("message"),
          docsUrl = f.optional("docs_url").filter(_ == s"https://docs.avatcado.com/errors/${error.code}"),
          vatNumber = f.optional("vat_number"),
          requesterVatNumber = f.optional("requester_vat_number"),
          eoriNumber = f.optional("eori_number"),
          plan = f.optional("plan"),
          limit = f.optionalCount("limit"),
          resetsAt = f.optionalTime("resets_at"),
          upgradeUrl = f.optional("upgrade_url").filter(_.matches("https://(www[.])?avatcado[.]com/dashboard/billing")),
          details = if f.has("details") then f.list("details")(row => FieldError(row.text("field"), row.text("message")))
            else Vector.empty
        )
      catch case NonFatal(_) => basic
    import AvatcadoError.*
    if error.code == "invalid_response" then InvalidResponse(details)
    else error.status match
      case 0 if error.code == "timeout" => Timeout(details)
      case 0 => Network(details)
      case 400 | 422 => InvalidRequest(details)
      case 401 => Authentication(details)
      case 403 => Permission(details)
      case 404 => NotFound(details)
      case 429 => RateLimited(details)
      case 502 | 503 | 504 => Unavailable(details)
      case _ => Api(details)

  private def vatResult(data: Fields): VatResult =
    VatResult(data.flag("valid"), data.id("vat_number"), data.country, data.company,
      data.time("requested_at"), data.optional("consultation_number"))

  private def validationError(f: Fields, fallback: Option[String] = None): ValidationError =
    ValidationError(f.id("code"), f.text("message"), f.optional("vat_number").orElse(fallback))

  private def item(row: Fields, historical: Boolean): BatchItem =
    if row.has("data") == row.has("error") then invalid()
    val meta = row.child("meta")
    if row.has("error") then
      val oldNumber = meta.optional("vat_number")
      val error = validationError(row.child("error"), oldNumber)
      if error.vatNumber.isEmpty then invalid()
      BatchItem.Failed(error, FailureMeta(oldNumber))
    else
      val status = if historical then meta.statusOption else Some(meta.provenance())
      val provenance = ItemMeta(meta.optional("source"), status, meta.optionalFlag("cached"),
        meta.optionalFlag("stale"), meta.optionalTime("cached_at"))
      BatchItem.Checked(vatResult(row.child("data")), provenance)

  private def batchResult(data: Fields, historical: Boolean): BatchResult =
    val results = data.list("results")(row => item(row, historical))
    val s = data.child("summary")
    val totals = BatchSummary(s.count("total"), s.count("succeeded"), s.count("failed"))
    val failed = results.count(_.isInstanceOf[BatchItem.Failed])
    if results.isEmpty || totals != BatchSummary(results.size, results.size - failed, failed) then invalid()
    BatchResult(results, totals)

  private def rateData(data: Fields): VatRate =
    VatRate(data.country, data.text("country_name"), data.id("currency"), data.decimal("standard_rate"),
      data.list("other_rates")(item => OtherRate(item.decimal("rate"), item.id("type"))), data.time("updated_at"))

  private def deliveryData(data: Fields): Delivery =
    Delivery(data.uuid("id"), data.id("event_type"), data.receiver, data.flag("success"),
      data.statusCode("response_status"), data.optionalCount("duration_ms"), data.attempt,
      data.time("created_at"))

  private def webhookMeta(meta: Fields): WebhookMeta =
    WebhookMeta(meta.requestId, meta.optional("source"), meta.statusOption, meta.optionalFlag("cached"),
      meta.optionalFlag("stale"), meta.optionalTime("cached_at"))

  def event(raw: Raw): WebhookEvent =
    val value = Fields(raw)
    val data = value.child("data")
    val created = value.time("created_at")
    value.id("event") match
      case "test" => WebhookEvent.Test(data.id("message"), created)
      case "validation.completed" =>
        WebhookEvent.Completed(vatResult(data), webhookMeta(value.child("meta")), created)
      case "validation.failed" =>
        val number = data.id("vat_number")
        val error = validationError(value.child("error"))
        if !error.vatNumber.contains(number) then invalid()
        WebhookEvent.Failed(number, data.optional("requester_vat_number"), webhookMeta(value.child("meta")), error, created)
      case "batch.completed" =>
        WebhookEvent.BatchCompleted(data.uuid("batch_id"), batchResult(data, historical = true), created)
      case _ => invalid()

private[scalasdk] final class Decoder(reply: WireResponse):
  import Decoder.*

  private lazy val data = Fields(reply.objectData)
  private val meta = Fields(reply.meta)
  private def result[A, M <: RequestMeta](value: A, metadata: M): Response[A, M] =
    Response(value, metadata, limits(reply.rateLimit), reply.status)
  private def simple[A](value: A): Response[A, RequestInfo] = result(value, RequestInfo(meta.requestId))

  def vat: Response[VatResult, VatMeta] =
    result(vatResult(data), VatMeta(meta.requestId, meta.optionalCount("request_duration_ms"), meta.mode,
      meta.id("source"), meta.provenance(), meta.flag("cached"), meta.flag("stale"), meta.optionalTime("cached_at")))

  def eori: Response[EoriResult, EoriMeta] =
    result(EoriResult(data.flag("valid"), data.id("eori_number"), data.country, data.company,
      data.time("requested_at")), EoriMeta(meta.requestId, meta.optionalCount("request_duration_ms"), meta.mode,
      meta.id("source"), meta.provenance(eori = true), meta.flag("cached"), meta.flag("stale"), meta.optionalTime("cached_at")))

  def batch(submitted: Int): Response[BatchResult, BatchMeta] =
    val completed = batchResult(data, historical = false)
    if completed.results.size != submitted then invalid()
    result(completed,
      BatchMeta(meta.requestId, meta.optionalCount("request_duration_ms"), meta.mode))

  def submission: Response[Submission, RequestInfo] =
    if data.text("status") != "pending" then invalid()
    simple(Submission(data.uuid("request_id"), SubmissionStatus.Pending, data.id("vat_number")))

  def batchSubmission(submitted: Int): Response[BatchSubmission, RequestInfo] =
    val total = data.count("total")
    val accepted = data.count("accepted")
    val id = Option.when(data.hasValue("batch_id"))(data.uuid("batch_id"))
    val rejected = data.list("rejected")(row => Rejection(row.id("vat_number"), validationError(row.child("error"))))
    if total == 0 || total != submitted || !data.has("batch_id") || total - accepted != rejected.size then invalid()
    val status = data.text("status") match
      case "pending" if accepted > 0 && id.nonEmpty => SubmissionStatus.Pending
      case "completed" if accepted == 0 && id.isEmpty => SubmissionStatus.Completed
      case _ => invalid()
    simple(BatchSubmission(id, status, total, accepted, rejected))

  def rates: Response[Vector[VatRate], RatesMeta] =
    val all = reply.listData.asScala.iterator.map(row => rateData(Fields(row))).toVector
    if meta.count("count") != all.size then invalid()
    result(all, RatesMeta(meta.requestId, Some(all.size)))

  def rate: Response[VatRate, RatesMeta] = result(rateData(data), RatesMeta(meta.requestId, None))

  def config: Response[WebhookConfig, RequestInfo] =
    simple(WebhookConfig(data.receiver, data.id("signing_secret"), data.flag("enabled"), data.time("created_at")))

  def deletion: Response[Deletion, RequestInfo] =
    if !data.flag("deleted") then invalid()
    simple(Deletion(true))

  def outcome: Response[DeliveryOutcome, RequestInfo] =
    simple(DeliveryOutcome(data.flag("success"), data.statusCode("status_code"), data.optionalCount("duration_ms")))

  def deliveries: Response[DeliveryPage, RequestInfo] =
    val page = DeliveryPage(data.list("deliveries")(deliveryData), data.flag("has_more"))
    if page.hasMore && page.deliveries.isEmpty then invalid()
    simple(page)

  def delivery: Response[DeliveryDetail, RequestInfo] =
    simple(DeliveryDetail(deliveryData(data), data.child("request_payload").payload,
      data.child("request_headers").headers, data.optional("response_body")))
