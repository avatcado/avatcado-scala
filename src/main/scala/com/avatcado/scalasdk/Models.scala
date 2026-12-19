package com.avatcado.scalasdk

import java.time.Instant
import java.util.UUID
import scala.concurrent.Future
import scala.concurrent.duration.FiniteDuration

/** Outcomes are explicit. A successful response may still report a negative registration check. */
type Result[+A] = Either[AvatcadoError, A]

/** Asynchronous SDK operation. Match on the result after the future completes. */
type Call[+A] = Future[Result[A]]

/** Sensitive response fields remain available to application code without default logging. */
private[scalasdk] trait Redacted:
  final override def toString: String = s"${getClass.getSimpleName}(redacted)"

/** Rate headers use None when omitted or malformed. */
final case class RateLimit(
    limit: Option[Int] = None,
    remaining: Option[Int] = None,
    reset: Option[Instant] = None,
    burstLimit: Option[Int] = None,
    burstRemaining: Option[Int] = None,
    retryAfter: Option[FiniteDuration] = None
)

/** The HTTP request ID differs from a queued validation job ID. */
sealed trait RequestMeta extends Redacted:
  def requestId: String

/** Successful HTTP exchange with endpoint-specific data and metadata. */
final case class Response[+A, +M <: RequestMeta](data: A, meta: M, rateLimit: RateLimit, status: Int) extends Redacted:
  def requestId: String = meta.requestId

/** Provenance of an answer, independent from its validity. */
enum SourceStatus:
  case Live, Cached, Unavailable, Degraded, Fallback
  case Unknown(value: String)

  final override def toString: String = productPrefix

/** Registry company details. Some countries supply a name without an address. */
final case class Company(name: String, address: Option[String]) extends Redacted

/** VAT and GST answer. A valid number can have no company or consultation reference. */
final case class VatResult(
    valid: Boolean,
    vatNumber: String,
    countryCode: String,
    company: Option[Company],
    requestedAt: Instant,
    consultationNumber: Option[String]
) extends Redacted

/** Customs registration answer. */
final case class EoriResult(
    valid: Boolean,
    eoriNumber: String,
    countryCode: String,
    company: Option[Company],
    requestedAt: Instant
) extends Redacted

/** HTTP request metadata for direct VAT checks. */
final case class VatMeta(
    requestId: String,
    requestDurationMs: Option[Int],
    mode: Option[String],
    source: String,
    sourceStatus: SourceStatus,
    cached: Boolean,
    stale: Boolean,
    cachedAt: Option[Instant]
) extends RequestMeta

/** HTTP request metadata for direct EORI checks. */
final case class EoriMeta(
    requestId: String,
    requestDurationMs: Option[Int],
    mode: Option[String],
    source: String,
    sourceStatus: SourceStatus,
    cached: Boolean,
    stale: Boolean,
    cachedAt: Option[Instant]
) extends RequestMeta

/** Metadata on a synchronous batch as a whole. */
final case class BatchMeta(requestId: String, requestDurationMs: Option[Int], mode: Option[String]) extends RequestMeta

/** Asynchronous submissions and webhook management return an HTTP correlation ID. */
final case class RequestInfo(requestId: String) extends RequestMeta

/** Only a list of rates includes a count. */
final case class RatesMeta(requestId: String, count: Option[Int]) extends RequestMeta

/** Per-item provenance. Older recorded callbacks may omit all fields. */
final case class ItemMeta(
    source: Option[String],
    sourceStatus: Option[SourceStatus],
    cached: Option[Boolean],
    stale: Option[Boolean],
    cachedAt: Option[Instant]
) extends Redacted

/** Signed event metadata. Request ID denotes the accepted job. */
final case class WebhookMeta(
    requestId: String,
    source: Option[String],
    sourceStatus: Option[SourceStatus],
    cached: Option[Boolean],
    stale: Option[Boolean],
    cachedAt: Option[Instant]
) extends Redacted

/** One failed validation. Treat the API message as sensitive and untrusted. */
final case class ValidationError(code: String, message: String, vatNumber: Option[String]) extends Redacted

/** Older batch errors repeat the submitted number here. */
final case class FailureMeta(vatNumber: Option[String]) extends Redacted

/** A checked item can have a negative answer. A failed item carries no validity decision. */
enum BatchItem extends Redacted:
  case Checked(data: VatResult, meta: ItemMeta)
  case Failed(error: ValidationError, meta: FailureMeta)

/** Completed negative checks count as successes. */
final case class BatchSummary(total: Int, succeeded: Int, failed: Int)

/** Results preserve order and duplicate numbers. */
final case class BatchResult(results: Vector[BatchItem], summary: BatchSummary) extends Redacted

/** A single job receives a callback. A batch with no accepted jobs completes inline. */
enum SubmissionStatus:
  case Pending, Completed

/** The request ID here belongs to the job and will appear in the webhook metadata. */
final case class Submission(requestId: UUID, status: SubmissionStatus, vatNumber: String) extends Redacted

/** One item rejected before dispatch. */
final case class Rejection(vatNumber: String, error: ValidationError) extends Redacted

/** A fully rejected batch carries no batch ID and sends no event. */
final case class BatchSubmission(
    batchId: Option[UUID],
    status: SubmissionStatus,
    total: Int,
    accepted: Int,
    rejected: Vector[Rejection]
) extends Redacted

/** Reduced or additional tax rate in percentage points. */
final case class OtherRate(rate: BigDecimal, rateType: String)

/** National tax rates as exact decimal percentages. */
final case class VatRate(
    countryCode: String,
    countryName: String,
    currency: String,
    standardRate: BigDecimal,
    otherRates: Vector[OtherRate],
    updatedAt: Instant
)

/** Keep the callback URL and signing secret on a trusted server. */
final case class WebhookConfig(url: String, signingSecret: String, enabled: Boolean, createdAt: Instant) extends Redacted

/** Whether the webhook configuration was removed. */
final case class Deletion(deleted: Boolean)

/** A test or replay can return HTTP 200 while the receiver reports failure. */
final case class DeliveryOutcome(success: Boolean, statusCode: Option[Int], durationMs: Option[Int])

/** Optional delivery history filter. */
enum DeliveryStatus:
  case Success, Failed

/** Summary of a recorded delivery. Missing status indicates no HTTP response. */
final case class Delivery(
    id: UUID,
    eventType: String,
    url: String,
    success: Boolean,
    responseStatus: Option[Int],
    durationMs: Option[Int],
    attemptNumber: Int,
    createdAt: Instant
) extends Redacted

/** Exact recorded JSON, including nulls and original field spelling. */
enum Json extends Redacted:
  case Obj(value: Map[String, Json])
  case Arr(value: Vector[Json])
  case Text(value: String)
  case Number(value: BigDecimal)
  case Bool(value: Boolean)
  case Null

/** The saved request, headers and receiver text contain sensitive untrusted data. */
final case class DeliveryDetail(
    delivery: Delivery,
    requestPayload: Map[String, Json],
    requestHeaders: Map[String, String],
    responseBody: Option[String]
) extends Redacted

/** Page cursor is the final delivery ID when another page is available. */
final case class DeliveryPage(deliveries: Vector[Delivery], hasMore: Boolean) extends Redacted:
  def nextCursor: Option[UUID] = if hasMore then deliveries.lastOption.map(_.id) else None

/** Signed callback payloads. Validate against the exact bytes before taking any action. */
enum WebhookEvent extends Redacted:
  case Test(message: String, createdAt: Instant)
  case Completed(data: VatResult, meta: WebhookMeta, createdAt: Instant)
  case Failed(vatNumber: String, requesterVatNumber: Option[String], meta: WebhookMeta,
              error: ValidationError, createdAt: Instant)
  case BatchCompleted(batchId: UUID, data: BatchResult, createdAt: Instant)

  /** Stable signed job key for durable deduplication. No business action is associated with a test event. */
  def eventKey: Option[String] = this match
    case Test(_, _) => None
    case Completed(_, meta, _) => Some(s"validation:${meta.requestId}")
    case Failed(_, _, meta, _, _) => Some(s"validation:${meta.requestId}")
    case BatchCompleted(id, _, _) => Some(s"batch:$id")
