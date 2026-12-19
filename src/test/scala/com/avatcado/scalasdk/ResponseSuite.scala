package com.avatcado.scalasdk

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{Await, Future}
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration.*

class ResponseSuite extends munit.FunSuite:
  private val number = "DE000000000"
  private val trace = """{"request_id":"trace","request_duration_ms":2}"""
  private val data = s"""{"valid":false,"vat_number":"$number","country_code":"DE","company":null,"requested_at":"2026-01-15T12:00:00Z"}"""
  private val provenance = """{"source":"test","source_status":"live","cached":false,"stale":false,"request_id":"trace"}"""
  private val uuid = "00000000-0000-4000-8000-000000000001"
  private val negative = s"""{"data":$data,"meta":$provenance}"""

  private def reply(body: String, status: Int = 200): AvatcadoClient =
    AvatcadoClient("synthetic", transport = Some { (_, _) => Future.successful(HttpReply.json(status, body)) })

  private def malformed(call: Call[Any], status: Int = 200): Future[Unit] =
    call.map { result =>
      val failure = result.swap.getOrElse(fail("Expected an unresolved result"))
      assert(failure.isInstanceOf[AvatcadoError.InvalidResponse])
      assertEquals(failure.status, status)
      assertEquals(failure.requestId, Some("trace"))
      assert(!failure.retryable)
    }

  test("observer failures cannot strand a successful write"):
    val calls = AtomicInteger()
    val client = AvatcadoClient("synthetic", onAttempt = _ => throw new IOException("private"),
      transport = Some { (_, _) =>
        calls.incrementAndGet()
        Future.successful(HttpReply.json(200, s"""{"data":{"deleted":true},"meta":$trace}"""))
      })
    val result = Await.result(client.webhooks.deleteConfig(), 2.seconds)
    assert(result.exists(_.data.deleted))
    assertEquals(calls.get(), 1)

  test("synchronous and asynchronous transport failures have the same retry policy"):
    Future.traverse(Vector(true, false)) { synchronous =>
      val count = AtomicInteger()
      val client = AvatcadoClient("synthetic", maxRetries = 1, transport = Some { (_, _) =>
        count.incrementAndGet()
        val failure = new IOException("private")
        if synchronous then throw failure else Future.failed(failure)
      }).withRequestId("trace")
      client.vat.validate(number).map { result =>
        val error = result.swap.getOrElse(fail("Expected network error"))
        assert(error.isInstanceOf[AvatcadoError.Network])
        assertEquals(error.requestId, Some("trace"))
        assert(error.retryable)
        assert(!error.toString.contains("private"))
        assertEquals(count.get(), 2)
      }
    }

  test("typed HTTP errors survive malformed optional fields"):
    val invalid = """{"code":"unauthorized","message":"private","upgrade_url":"https://untrusted.invalid/"}"""
    val body = s"""{"error":$invalid,"meta":{"request_id":"trace","validation_id":23}}"""
    reply(body, 401).vat.validate(number).map { result =>
      val error = result.swap.getOrElse(fail("Expected authentication error"))
      assert(error.isInstanceOf[AvatcadoError.Authentication])
      assertEquals(error.requestId, Some("trace"))
      assertEquals(error.status, 401)
      assertEquals(error.problem.validationId, None)
      assertEquals(error.problem.upgradeUrl, None)
      assert(!error.toString.contains("private"))
    }

  test("invalid provenance never becomes a negative registration"):
    val cases = Vector(
      negative.replace("live", "cached"), negative.replace("live", " "),
      negative.replace("\"stale\":false", "\"stale\":true"),
      negative.replace("\"cached\":false", "\"cached\":true"),
      negative.replace("\"country_code\":\"DE\"", "\"country_code\":\"?\""),
      negative.replace("\"source\":", "\"mode\":\"unknown\",\"source\":")
    )
    val eori = negative.replace("vat_number", "eori_number").replace("live", "fallback")
    Future.sequence(cases.map(value => malformed(reply(value).vat.validate(number))) :+
      malformed(reply(eori).eori.validate(number)))

  test("completed and queued batches account for every input including duplicates"):
    val values = Vector(number, number)
    val batch = s"""{"data":{"results":[$negative],"summary":{"total":1,"succeeded":1,"failed":0}},"meta":$trace}"""
    val queued = s"""{"data":{"batch_id":"$uuid","status":"pending","total":1,"accepted":1,"rejected":[]},"meta":$trace}"""
    val missing = batch.replace(provenance, """{"cached":false,"stale":false}""")
    Future.sequence(Vector(
      malformed(reply(batch).vat.validateBatch(values)),
      malformed(reply(missing).vat.validateBatch(Vector(number))),
      malformed(reply(queued, 202).vat.submitBatch(values), 202)
    ))

  test("webhook management requires trustworthy confirmation and valid attempt details"):
    def sdk(content: String) = reply(s"""{"data":$content,"meta":$trace}""")
    val config = """{"enabled":true,"url":"http://example.test/receive","signing_secret":"example-key","created_at":"2026-01-15T12:00:00Z"}"""
    val row = s"""{"id":"$uuid","event_type":"test","url":"https://example.test/receive","response_status":200,"duration_ms":0,"success":true,"attempt_number":0,"created_at":"2026-01-15T12:00:00Z"}"""
    Future.sequence(Vector(
      malformed(sdk("""{"deleted":false}""").webhooks.deleteConfig()),
      malformed(sdk("""{"success":false,"status_code":701,"duration_ms":0}""").webhooks.test()),
      malformed(sdk(config).webhooks.getConfig()),
      malformed(sdk(s"""{"has_more":true,"deliveries":[$row]}""").webhooks.listDeliveries())
    ))

  test("unknown source status stays inspectable without formatting sensitive text"):
    val extra = "private-reference"
    reply(negative.replace("live", extra)).vat.validate(number).map { result =>
      val response = result.getOrElse(fail("Expected a forward-compatible answer"))
      assertEquals(response.meta.sourceStatus, SourceStatus.Unknown(extra))
      assert(!response.meta.sourceStatus.toString.contains(extra))
    }
