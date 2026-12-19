package com.avatcado.scalasdk

import com.avatcado.core.WireJson
import java.net.{URI, URLDecoder}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Locale
import scala.collection.mutable
import scala.concurrent.Future
import scala.jdk.CollectionConverters.*

/**
 * Deterministic FIFO transport for application tests. All responses pass through the real decoder.
 * Call verify after each scenario to reject unused expectations and unexpected requests.
 */
final class AvatcadoMock extends Transport:
  private val expected = mutable.Queue.empty[HttpRequest => Option[HttpReply]]
  private var received = 0
  private var mismatch = false

  /** An ordinary client with a synthetic credential and no network access. */
  lazy val client: AvatcadoClient = AvatcadoClient("avat_test_sdk_fixture", transport = Some(this))

  /** Expect an exact VAT number, including any original formatting. */
  def vat(number: String): Validation = new Validation(number, false)

  /** Expect an exact EORI number. */
  def eori(number: String): Validation = new Validation(number, true)

  /** Queue a raw reply for a method and path, including any query string. */
  def respond(method: String, path: String, reply: HttpReply): AvatcadoMock =
    add(request => Option.when(request.method == method && request.url == "https://api.avatcado.com" + path)(reply))

  /** Total submitted attempts. */
  def callCount: Int = synchronized(received)

  /** Assert every expected call was consumed and no extra calls occurred. */
  def verify(): Unit = synchronized {
    if mismatch || expected.nonEmpty then throw new AssertionError("Avatcado mock expectations were not met")
  }

  private def add(answer: HttpRequest => Option[HttpReply]): AvatcadoMock = synchronized {
    expected.enqueue(answer)
    this
  }

  override def send(request: HttpRequest, cancellation: Cancellation): Future[HttpReply] = synchronized {
    received += 1
    expected.dequeueFirst(_ => true).flatMap(_(request)) match
      case Some(reply) => Future.successful(reply)
      case None =>
        mismatch = true
        Future.failed(new IllegalStateException("Unexpected Avatcado request"))
  }

  /** Select the response for an expected validation. */
  final class Validation private[AvatcadoMock] (number: String, customs: Boolean):
    require(number.length >= 2, "Include the country prefix")

    /** Simulate a valid registration without public company details. */
    def valid(): AvatcadoMock = enqueue(200, true)

    /** Simulate a completed negative registry answer. */
    def invalid(): AvatcadoMock = enqueue(200, false)

    /** Simulate invalid syntax. */
    def malformed(): AvatcadoMock = enqueue(422, false)

    /** Simulate a temporary upstream failure. */
    def unavailable(): AvatcadoMock = enqueue(503, false)

    private def enqueue(status: Int, valid: Boolean): AvatcadoMock =
      val field = if customs then "eori_number" else "vat_number"
      val path = if customs then "/v1/eori/validate" else "/v1/validate"
      add { request =>
        val uri = URI.create(request.url)
        val matches = Option(uri.getRawQuery).exists(_.split("&").exists { param =>
          param.startsWith(field + "=") && URLDecoder.decode(param.substring(field.length + 1), UTF_8) == number
        })
        Option.when(request.method == "GET" && uri.getRawPath == path && matches) {
          val id = request.headers("x-request-id")
          val body =
            if status == 200 then
              val data = Map[String, Any]("valid" -> valid, field -> number, "company" -> null,
                "country_code" -> number.take(2).toUpperCase(Locale.ROOT), "requested_at" -> "2026-01-15T12:00:00Z")
              val meta = Map[String, Any]("request_id" -> id, "mode" -> "test", "source" -> "test",
                "source_status" -> "live", "cached" -> false, "stale" -> false)
              Map("data" -> data.asJava, "meta" -> meta.asJava)
            else
              val code = if status == 503 then "upstream_unavailable"
                else if customs then "invalid_eori_format" else "invalid_vat_format"
              Map("error" -> Map("code" -> code, "message" -> "Fixture response", field -> number).asJava,
                "meta" -> Map("request_id" -> id).asJava)
          HttpReply(status, Map("content-type" -> "application/json"), WireJson.write(body.asJava).toVector)
        }
      }
