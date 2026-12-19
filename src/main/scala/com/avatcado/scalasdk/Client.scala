package com.avatcado.scalasdk

import com.avatcado.core.{AvatcadoCore, CoreException, Operation, WireResponse}
import java.net.URI
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CancellationException
import scala.concurrent.{Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** Reusable, immutable client. Each call returns a Scala future containing a typed result. */
final class AvatcadoClient private (
    underlying: AvatcadoCore,
    requestId: Option[String],
    cancellation: Option[Cancellation]
):
  /** Direct and queued VAT or GST validation. */
  val vat = new VatService(this)

  /** EU and UK customs registration. */
  val eori = new EoriService(this)

  /** Standard and reduced tax rates. */
  val rates = new RatesService(this)

  /** Webhook endpoint configuration and delivery history. */
  val webhooks = new WebhooksService(this)

  /** Shares the pool and configuration while setting a caller-defined opaque correlation ID. */
  def withRequestId(id: String): AvatcadoClient =
    new AvatcadoClient(underlying, Some(id), cancellation)

  /** Returns a client scope whose current and future calls stop when the token is cancelled. */
  def withCancellation(signal: Cancellation): AvatcadoClient =
    new AvatcadoClient(underlying, requestId, Some(signal))

  private[scalasdk] def call[A, M <: RequestMeta](op: Operation, arguments: Map[String, Any] = Map.empty)(
      decode: Decoder => Response[A, M]
  ): Call[Response[A, M]] =
    val result = Promise[Result[Response[A, M]]]()
    if cancellation.exists(_.isCancelled) then result.success(Left(AvatcadoError.Cancelled))
    else
      try
        val argumentsJava = arguments.map {
          case (key, values: Seq[?]) => key -> values.asJava
          case (key, value) => key -> value.asInstanceOf[AnyRef]
        }.asJava
        val pending = underlying.executeAsync(op, argumentsJava, requestId.orNull)
        val detach = cancellation.map(_.onCancel(() => pending.cancel(true)))
        pending.whenComplete { (response, failure) =>
          detach.foreach(_())
          val outcome =
            try
              failure match
                case null => Right(decode(Decoder(response)))
                case _: CancellationException => Left(AvatcadoError.Cancelled)
                case error: CoreException => Left(Decoder.failure(error))
                case _ => Left(AvatcadoError.Network(Problem("network_error")))
            catch
              case NonFatal(_) =>
                val issue =
                  if response == null then Problem("invalid_response", requestId = requestId)
                  else Problem("invalid_response", response.status,
                    Option(response.meta.get("request_id")).collect { case id: String => id },
                    rateLimit = Decoder.limits(response.rateLimit))
                Left(AvatcadoError.InvalidResponse(issue))
          result.trySuccess(outcome)
        }
      catch
        case _: IllegalArgumentException => result.trySuccess(Left(AvatcadoError.InvalidArgument))
        case NonFatal(_) => result.trySuccess(Left(AvatcadoError.Network(Problem("network_error"))))
    result.future

object AvatcadoClient:
  /**
   * Builds a pooled client. All timeouts include body consumption.
   * @param apiKey server-side key, including its prefix
   * @param baseUrl canonical API origin or explicit HTTP loopback gateway
   * @param timeout maximum time for an attempt
   * @param totalTimeout maximum elapsed budget including retry waits
   * @param maxRetries additional safe attempts, zero through ten
   * @param maxRetryDelay skip a retry when its required delay would exceed this cap
   * @param transport optional Scala HTTP adapter for tests or application infrastructure
   * @param onAttempt receives one event per completed attempt
   */
  def apply(
      apiKey: String,
      baseUrl: String = "https://api.avatcado.com",
      timeout: FiniteDuration = 10.seconds,
      totalTimeout: FiniteDuration = 30.seconds,
      maxRetries: Int = 0,
      maxRetryDelay: FiniteDuration = 5.seconds,
      transport: Option[Transport] = None,
      onAttempt: Attempt => Unit = _ => ()
  ): AvatcadoClient =
    val uri =
      try URI.create(baseUrl)
      catch case NonFatal(_) => throw new IllegalArgumentException("Invalid Avatcado origin")
    val options = AvatcadoCore.builder()
      .apiKey(apiKey)
      .userAgent("avatcado-scala/0.1.0")
      .baseUrl(uri)
      .timeout(Duration.ofNanos(timeout.toNanos))
      .totalTimeout(Duration.ofNanos(totalTimeout.toNanos))
      .maxRetries(maxRetries)
      .maxRetryDelay(Duration.ofNanos(maxRetryDelay.toNanos))
      .onAttempt { value =>
        // Scala callbacks can throw checked exceptions across the Java boundary.
        // An observer failure must never strand a completed exchange.
        try onAttempt(Bridge.attempt(value))
        catch
          case _: InterruptedException => Thread.currentThread().interrupt()
          case NonFatal(_) => ()
      }
    transport.foreach(adapter => options.transport(Bridge.transport(adapter)))
    new AvatcadoClient(options.build(), None, None)

/** VAT and GST endpoints. None inherits service defaults, including those affected by a requester. */
final class VatService private[scalasdk] (client: AvatcadoClient):
  private def options(requester: Option[String], cache: Option[Boolean], fallback: Option[Boolean]): Map[String, Any] =
    Map.empty[String, Any] ++ requester.map("requester_vat_number" -> _) ++
      cache.map("cache" -> _) ++ fallback.map("fallback" -> _)

  /** Checks one number directly. A negative answer is still a successful check. */
  def validate(
      vatNumber: String,
      requesterVatNumber: Option[String] = None,
      cache: Option[Boolean] = None,
      fallback: Option[Boolean] = None
  ): Call[Response[VatResult, VatMeta]] =
    client.call(Operation.VALIDATE_VAT_NUMBER,
      options(requesterVatNumber, cache, fallback) + ("vat_number" -> vatNumber))(_.vat)

  /** Checks up to 50 numbers in order, preserving failures and duplicates. */
  def validateBatch(
      vatNumbers: Seq[String],
      requesterVatNumber: Option[String] = None,
      cache: Option[Boolean] = None,
      fallback: Option[Boolean] = None
  ): Call[Response[BatchResult, BatchMeta]] =
    client.call(Operation.BATCH_VALIDATE_VAT_NUMBERS,
      options(requesterVatNumber, cache, fallback) + ("vat_numbers" -> vatNumbers))(_.batch(vatNumbers.size))

  /** Queues one check. Await a signed callback for the actual result. */
  def submit(
      vatNumber: String,
      requesterVatNumber: Option[String] = None,
      cache: Option[Boolean] = None,
      fallback: Option[Boolean] = None
  ): Call[Response[Submission, RequestInfo]] =
    client.call(Operation.ASYNC_VALIDATE_VAT_NUMBER,
      options(requesterVatNumber, cache, fallback) + ("vat_number" -> vatNumber))(_.submission)

  /** Queues accepted items and reports inline rejections. */
  def submitBatch(
      vatNumbers: Seq[String],
      requesterVatNumber: Option[String] = None,
      cache: Option[Boolean] = None,
      fallback: Option[Boolean] = None
  ): Call[Response[BatchSubmission, RequestInfo]] =
    client.call(Operation.ASYNC_BATCH_VALIDATE_VAT_NUMBERS,
      options(requesterVatNumber, cache, fallback) + ("vat_numbers" -> vatNumbers))(_.batchSubmission(vatNumbers.size))

/** EORI checks for customs registrations. */
final class EoriService private[scalasdk] (client: AvatcadoClient):
  /** Set cache to Some(false) for a fresh lookup. */
  def validate(eoriNumber: String, cache: Option[Boolean] = None): Call[Response[EoriResult, EoriMeta]] =
    client.call(Operation.VALIDATE_EORI_NUMBER,
      Map[String, Any]("eori_number" -> eoriNumber) ++ cache.map("cache" -> _))(_.eori)

/** Sales tax rates. */
final class RatesService private[scalasdk] (client: AvatcadoClient):
  /** Lists all supported countries. */
  def list(): Call[Response[Vector[VatRate], RatesMeta]] =
    client.call(Operation.LIST_VAT_RATES)(_.rates)

  /** Looks up a two-letter country code. */
  def get(countryCode: String): Call[Response[VatRate, RatesMeta]] =
    client.call(Operation.GET_VAT_RATE_BY_COUNTRY, Map("country_code" -> countryCode))(_.rate)

/** Manage one receiver and its delivery history. Verify incoming events separately with WebhookVerifier. */
final class WebhooksService private[scalasdk] (client: AvatcadoClient):
  /** Retrieves the receiver and sensitive signing secret. */
  def getConfig(): Call[Response[WebhookConfig, RequestInfo]] =
    client.call(Operation.GET_WEBHOOK_CONFIG)(_.config)

  /** Creates or updates an HTTPS receiver. Omitting enabled turns delivery on. */
  def setConfig(url: String, enabled: Option[Boolean] = None): Call[Response[WebhookConfig, RequestInfo]] =
    client.call(Operation.PUT_WEBHOOK_CONFIG, Map[String, Any]("url" -> url) ++ enabled.map("enabled" -> _))(_.config)

  /** Removes the current receiver. */
  def deleteConfig(): Call[Response[Deletion, RequestInfo]] =
    client.call(Operation.DELETE_WEBHOOK_CONFIG)(_.deletion)

  /** Delivers a test event. Inspect data.success for the receiver status. */
  def test(): Call[Response[DeliveryOutcome, RequestInfo]] =
    client.call(Operation.TEST_WEBHOOK)(_.outcome)

  /** Lists recorded attempts. Continue with the last delivery ID when hasMore is true. */
  def listDeliveries(
      limit: Option[Int] = None,
      cursor: Option[UUID] = None,
      status: Option[DeliveryStatus] = None
  ): Call[Response[DeliveryPage, RequestInfo]] =
    val options = Map.empty[String, Any] ++ limit.map("limit" -> _) ++ cursor.map(id => "cursor" -> id.toString) ++
      status.map(value => "status" -> value.toString.toLowerCase(java.util.Locale.ROOT))
    client.call(Operation.LIST_WEBHOOK_DELIVERIES, options)(_.deliveries)

  /** Retrieves sensitive request payload, headers and receiver evidence. */
  def getDelivery(id: UUID): Call[Response[DeliveryDetail, RequestInfo]] =
    client.call(Operation.GET_WEBHOOK_DELIVERY, Map("id" -> id.toString))(_.delivery)

  /** Delivers a recorded payload again to the current endpoint. */
  def replayDelivery(id: UUID): Call[Response[DeliveryOutcome, RequestInfo]] =
    client.call(Operation.REPLAY_WEBHOOK_DELIVERY, Map("id" -> id.toString))(_.outcome)
