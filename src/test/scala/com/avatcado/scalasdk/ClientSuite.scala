package com.avatcado.scalasdk

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.{Future, Promise}
import scala.concurrent.duration.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.UUID

class ClientSuite extends munit.FunSuite:
  test("negative answers, malformed numbers and outages remain separate"):
    val mock = AvatcadoMock()
      .vat("DE000000000").invalid()
      .vat("DE123").malformed()
      .vat("DE999999999").unavailable()
    val client = mock.client
    for
      negative <- client.vat.validate("DE000000000")
      malformed <- client.vat.validate("DE123")
      unavailable <- client.vat.validate("DE999999999")
    yield
      assert(negative.exists(response => !response.data.valid))
      assert(malformed.left.exists(_.isInstanceOf[AvatcadoError.InvalidRequest]))
      assert(unavailable.left.exists(_.isInstanceOf[AvatcadoError.Unavailable]))
      mock.verify()

  test("cancelling the shared token aborts the active HTTP call"):
    val token = Cancellation()
    val cancelled = Promise[Unit]()
    val client = AvatcadoClient("synthetic", transport = Some { (_, signal) =>
      signal.onCancel(() => cancelled.trySuccess(()))
      Promise[HttpReply]().future
    })
    val call = client.withCancellation(token).vat.validate("DE111111111")
    assert(token.cancel())
    assert(!token.cancel())
    for
      result <- call
      _ <- cancelled.future
    yield assertEquals(result, Left(AvatcadoError.Cancelled))

  test("pre-cancelled and invalid calls never reach HTTP"):
    val token = Cancellation()
    token.cancel()
    val mock = AvatcadoMock()
    for
      first <- mock.client.withCancellation(token).rates.list()
      second <- mock.client.rates.get("..")
      third <- mock.client.webhooks.listDeliveries(limit = Some(51))
      fourth <- mock.client.webhooks.setConfig("http://example.test")
    yield
      assertEquals(first, Left(AvatcadoError.Cancelled))
      for error <- List(second, third, fourth) do assertEquals(error.left.toOption, Some(AvatcadoError.InvalidArgument))
      assertEquals(mock.callCount, 0)

  test("cancelling backoff prevents further attempts"):
    val token = Cancellation()
    val seen = AtomicInteger()
    val retry = Promise[Unit]()
    val client = AvatcadoClient("synthetic", maxRetries = 1,
      transport = Some { (_, _) =>
        seen.incrementAndGet()
        Future.successful(HttpReply.json(503, "{}"))
      },
      onAttempt = attempt => if attempt.willRetry then retry.trySuccess(())
    )
    val call = client.withCancellation(token).vat.validate("DE111111111")
    for
      _ <- retry.future
      _ = token.cancel()
      result <- call
    yield
      assertEquals(result, Left(AvatcadoError.Cancelled))
      assertEquals(seen.get(), 1)

  test("timeouts cancel the transport and remain typed"):
    val aborted = Promise[Unit]()
    val client = AvatcadoClient("synthetic", totalTimeout = 100.millis,
      transport = Some { (_, signal) =>
        signal.onCancel(() => aborted.trySuccess(()))
        Promise[HttpReply]().future
      })
    for
      result <- client.rates.list()
      _ <- aborted.future
    yield
      assert(result.left.exists(_.isInstanceOf[AvatcadoError.Timeout]))

  test("ambiguous writes never retry and transport exceptions remain private"):
    val seen = AtomicInteger()
    val client = AvatcadoClient("synthetic", maxRetries = 2,
      transport = Some { (_, _) =>
        seen.incrementAndGet()
        Future.failed(new RuntimeException("sensitive"))
      })
    val writes = Vector(
      client.vat.submit("DE111111111"), client.vat.submitBatch(Vector("DE111111111")),
      client.vat.validateBatch(Vector("DE111111111")), client.webhooks.deleteConfig(),
      client.webhooks.setConfig("https://example.test"), client.webhooks.test(),
      client.webhooks.replayDelivery(UUID.randomUUID())
    )
    Future.sequence(writes).map { results =>
      assertEquals(seen.get(), writes.size)
      results.foreach { result =>
        assert(result.left.exists {
          case AvatcadoError.Network(detail) => !detail.retryable
          case _ => false
        })
        assert(!result.toString.contains("sensitive"))
      }
    }

  test("a structured burst refusal can safely repeat a write"):
    val first = """{"error":{"code":"burst_limit_exceeded","message":"limit"},"meta":{"request_id":"test"}}"""
    val second = """{"data":{"success":false,"status_code":500,"duration_ms":42},"meta":{"request_id":"test"}}"""
    val seen = AtomicInteger()
    val client = AvatcadoClient("synthetic", maxRetries = 1, transport = Some { (_, _) =>
      Future.successful(if seen.incrementAndGet() == 1 then HttpReply.json(429, first, Map("Retry-After" -> "0"))
        else HttpReply.json(200, second))
    })
    client.withRequestId("test").webhooks.test().map { result =>
      assertEquals(seen.get(), 2)
      assert(result.exists(response => !response.data.success))
    }

  test("optional values keep their distinct states and sensitive formatting is safe"):
    val traces = Promise[Attempt]()
    val calls = Promise[HttpRequest]()
    val client = AvatcadoClient("sensitive", transport = Some { (req, _) =>
      calls.trySuccess(req)
      Future.successful(HttpReply.json(200, """{"data":{"valid":"false"},"meta":{"request_id":"sensitive"}}"""))
    }, onAttempt = event => traces.trySuccess(event))
    for
      result <- client.withRequestId("sensitive").vat.validate("DE111111111", Some("NL111111111B01"), Some(false), Some(true))
      req <- calls.future
      event <- traces.future
    yield
      assert(req.url.endsWith("?vat_number=DE111111111&requester_vat_number=NL111111111B01&cache=false&fallback=true"))
      assert(result.left.exists(_.isInstanceOf[AvatcadoError.InvalidResponse]))
      assertEquals(event.number, 1)
      for value <- Vector(result.toString, req.toString, event.toString, client.toString,
            WebhookConfig("https://sensitive.example.test", "sensitive", true, java.time.Instant.EPOCH).toString) do
        assert(!value.contains("sensitive"))

  test("unknown optional fields and missing company details do not erase a positive result"):
    val json = """{"data":{"valid":true,"vat_number":"DE111111111","country_code":"DE","company":null,
      "requested_at":"2026-01-15T12:00:00Z","extra":3},
      "meta":{"source":"future","source_status":"new","request_id":"opaque","cached":false,"stale":false}}"""
    val mock = AvatcadoMock().respond("GET", "/v1/validate?vat_number=DE111111111", HttpReply.json(200, json))
    mock.client.vat.validate("DE111111111").map {
      case Right(answer) =>
        assert(answer.data.valid)
        assertEquals(answer.data.company, None)
        assertEquals(answer.data.consultationNumber, None)
        assertEquals(answer.meta.sourceStatus, SourceStatus.Unknown("new"))
        mock.verify()
      case Left(_) => fail("A compatible response was rejected")
    }
