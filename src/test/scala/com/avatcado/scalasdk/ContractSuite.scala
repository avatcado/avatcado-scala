package com.avatcado.scalasdk

import java.nio.file.Path
import scala.concurrent.{ExecutionContext, Future}

class ContractSuite extends munit.FunSuite:
  import GatewayCheck.*
  given ExecutionContext = ExecutionContext.global

  private val fixture = readFixture(Path.of("tests/fixtures/contract-v1.json"))

  test("fixture membership and protected origin"):
    assertEquals(fixture.cases.size, 53)
    assertEquals(fixture.cases.map(_("operation")).distinct.size, 14)
    assertEquals(fixture.callbacks.size, 5)
    for invalid <- Seq("", "https://api.avatcado.com", "http://127.0.0.1", "http://localhost:8800",
        "http://127.0.0.1:8800/path", "http://127.0.0.1:65536", "http://127.0.0.1:0") do
      intercept[IllegalArgumentException](origin(invalid))
    assertEquals(origin("http://127.0.0.1:8800").getPort, 8800)

  for scenario <- fixture.cases do
    test("contract " + scenario("id")) {
      val request = obj(scenario("request"))
      val response = obj(scenario("response"))
      var sent = Vector.empty[HttpRequest]
      val transport = new Transport:
        def send(req: HttpRequest, cancellation: Cancellation): Future[HttpReply] =
          sent = sent :+ req
          Future.successful(HttpReply(int(response("status")), headers(response), bytes(response("body")).toVector))
      val client = AvatcadoClient("avat_test_sdk_fixture", transport = Some(transport))
      check(client, scenario).map { _ =>
        assertEquals(sent.size, 1)
        val actual = sent.head
        assertEquals(actual.method, request("method").toString)
        assertEquals(actual.url, "https://api.avatcado.com" + request("path"))
        assertEquals(actual.headers("authorization"), "Bearer avat_test_sdk_fixture")
        assertEquals(actual.headers("accept"), "application/json")
        assert(actual.headers("user-agent").startsWith("avatcado-scala/"))
        headers(request).foreach((key, value) => assertEquals(actual.headers(key), value))
        request.get("body") match
          case Some(body) => assert(read(actual.body.toArray) == body)
          case None =>
            assert(actual.body.isEmpty)
            assert(!actual.headers.contains("content-type"))
        callbacks(scenario).foreach(event => verifyCallback(event, fixture.secret))
      }
    }
