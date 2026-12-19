package com.avatcado.scalasdk

import com.avatcado.core.WireJson
import java.net.URI
import java.net.http.HttpClient
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.{Locale, UUID}
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** Standalone installed-package consumer. The protected gateway owns revision and fixture enforcement. */
object GatewayCheck:
  type Obj = Map[String, Any]
  private val key = "avat_test_sdk_fixture"
  private val budget = 5.minutes

  final case class Fixture(cases: Vector[Obj], secret: String):
    val callbacks: Vector[Obj] = cases.flatMap(GatewayCheck.callbacks)
    override def toString: String = "Fixture(redacted)"

  def readFixture(path: Path): Fixture =
    val root = obj(read(Files.readAllBytes(path)))
    require(root("version") == 1)
    val result = Fixture(array(root("cases")).map(obj), root("webhook_secret").toString)
    require(result.cases.size == 53 && result.callbacks.size == 5)
    result

  def read(bytes: Array[Byte]): java.util.Map[String, Object] = WireJson.readObject(bytes)
  def bytes(value: Any): Array[Byte] = WireJson.write(value.asInstanceOf[AnyRef])
  def obj(value: Any): Obj = value.asInstanceOf[java.util.Map[String, Object]].asScala.toMap
  def array(value: Any): Vector[Any] = value.asInstanceOf[java.util.List[?]].asScala.toVector
  def int(value: Any): Int = value.asInstanceOf[Int]
  def headers(row: Obj): Map[String, String] = obj(row("headers")).map((k, v) => k -> v.toString)
  def callbacks(row: Obj): Vector[Obj] = row.get("callbacks").toVector.flatMap(array).map(obj)

  def origin(value: String): URI =
    require(value.matches("http://127[.]0[.]0[.]1:[1-9][0-9]{0,4}"))
    val uri = URI.create(value)
    require(uri.getPort <= 65535)
    uri

  def main(args: Array[String]): Unit =
    try
      given ExecutionContext = ExecutionContext.global
      val url = origin(sys.env.getOrElse("AVATCADO_BASE_URL", ""))
      val fixture = readFixture(Path.of(args.headOption.getOrElse("contract.json")))
      val client = AvatcadoClient(key, baseUrl = url.toString, timeout = budget, totalTimeout = budget)
      Await.result(Future.sequence(fixture.cases.map(check(client, _))), budget + 10.seconds)
      val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
        .followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build()
      val request = java.net.http.HttpRequest.newBuilder(url.resolve("/__sdk/callbacks"))
        .timeout(java.time.Duration.ofSeconds(budget.toSeconds))
        .header("authorization", "Bearer " + key).build()
      val response = http.send(request, java.net.http.HttpResponse.BodyHandlers.ofString(UTF_8))
      require(response.statusCode == 200)
      val events = obj(read(("{\"items\":" + response.body + "}").getBytes(UTF_8)))
      require(array(events("items")).map(obj) == fixture.callbacks)
      fixture.callbacks.foreach(verifyCallback(_, fixture.secret))
      println("Scala gateway checks passed")
    catch
      case NonFatal(_) =>
        System.err.println("Scala gateway checks failed")
        sys.exit(1)

  private def invoke(client: AvatcadoClient, scenario: Obj): Call[Response[Any, RequestMeta]] =
    val request = obj(scenario("request"))
    val scoped = client.withRequestId(headers(request)("x-request-id"))
    val uri = URI.create(request("path").toString)
    val parts = uri.getPath.split("/")
    val query = Option(uri.getQuery).toVector.flatMap(_.split("&")).map { pair =>
      val values = pair.split("=", 2)
      values(0) -> values(1)
    }.toMap
    val args = request.get("body").map(obj).getOrElse(Map.empty) ++ query
    def text(key: String) = args(key).toString
    def flag(key: String) = args.get(key).map(_.toString.toBoolean)
    def numbers = array(args("vat_numbers")).map(_.toString)
    val requester = args.get("requester_vat_number").map(_.toString)
    val cache = flag("cache")
    val fallback = flag("fallback")
    scenario("operation") match
      case "validateVatNumber" => scoped.vat.validate(text("vat_number"), requester, cache, fallback)
      case "batchValidateVatNumbers" => scoped.vat.validateBatch(numbers, requester, cache, fallback)
      case "asyncValidateVatNumber" => scoped.vat.submit(text("vat_number"), requester, cache, fallback)
      case "asyncBatchValidateVatNumbers" => scoped.vat.submitBatch(numbers, requester, cache, fallback)
      case "validateEoriNumber" => scoped.eori.validate(text("eori_number"), cache)
      case "listVatRates" => scoped.rates.list()
      case "getVatRateByCountry" => scoped.rates.get(parts(3))
      case "getWebhookConfig" => scoped.webhooks.getConfig()
      case "putWebhookConfig" => scoped.webhooks.setConfig(text("url"), flag("enabled"))
      case "deleteWebhookConfig" => scoped.webhooks.deleteConfig()
      case "testWebhook" => scoped.webhooks.test()
      case "listWebhookDeliveries" => scoped.webhooks.listDeliveries(
        args.get("limit").map(_.toString.toInt),
        args.get("cursor").map(v => UUID.fromString(v.toString)),
        args.get("status").map(v => DeliveryStatus.valueOf(v.toString.capitalize)))
      case "getWebhookDelivery" => scoped.webhooks.getDelivery(UUID.fromString(parts(4)))
      case "replayWebhookDelivery" => scoped.webhooks.replayDelivery(UUID.fromString(parts(4)))
      case _ => throw new AssertionError("Missing Scala operation")

  def check(client: AvatcadoClient, scenario: Obj)(using ExecutionContext): Future[Unit] =
    val expected = obj(scenario("response"))
    val body = obj(expected("body"))
    invoke(client, scenario).map { answer =>
      val limit = answer match
        case Right(response) =>
          require(expected("status") == response.status)
          compare(body("data"), response.data)
          compare(body("meta"), response.meta)
          response.rateLimit
        case Left(error) =>
          require(expected("status") == error.status)
          require(error.requestId == obj(body("meta")).get("request_id"))
          compare(body("error"), error.problem)
          error.rateLimit
      val h = headers(expected)
      require(limit.limit == h.get("x-ratelimit-limit").map(_.toInt))
      require(limit.remaining == h.get("x-ratelimit-remaining").map(_.toInt))
      require(limit.retryAfter == h.get("retry-after").map(_.toLong.seconds))
    }

  def verifyCallback(callback: Obj, secret: String): Unit =
    val body = callback("body").toString.getBytes(UTF_8)
    val h = headers(callback)
    val now = Instant.ofEpochSecond(h("x-avatcado-timestamp").toLong)
    val result = WebhookVerifier.verify(body, h, secret, now)
    val fields = obj(read(body))
    val created = Instant.parse(fields("created_at").toString)
    val event = result.toOption.getOrElse(throw new AssertionError("Callback rejected"))
    require(event.eventKey.isDefined == (fields("event") != "test"))
    event match
      case WebhookEvent.Test(message, time) =>
        require(fields("event") == "test" && created == time && obj(fields("data"))("message") == message)
      case WebhookEvent.Completed(data, meta, time) =>
        require(fields("event") == "validation.completed" && created == time)
        compare(fields("data"), data)
        compare(fields("meta"), meta)
      case WebhookEvent.Failed(number, requester, meta, error, time) =>
        require(fields("event") == "validation.failed" && created == time)
        require(obj(fields("data"))("vat_number") == number)
        require(obj(fields("data")).get("requester_vat_number") == requester)
        compare(fields("meta"), meta)
        compare(fields("error"), error)
      case WebhookEvent.BatchCompleted(id, data, time) =>
        require(fields("event") == "batch.completed" && created == time)
        require(obj(fields("data"))("batch_id") == id.toString)
        compare(obj(fields("data"))("results"), data.results)
        compare(obj(fields("data"))("summary"), data.summary)
    require(WebhookVerifier.verify(body :+ ' '.toByte, h, secret, now).isLeft)
    require(WebhookVerifier.verify(body, h, secret, now.plusSeconds(301)).isLeft)
    require(WebhookVerifier.verify(body, h, secret, now.minusSeconds(301)).isLeft)
    require(WebhookVerifier.verify(body, h, secret, now, 301.seconds).isLeft)
    require(WebhookVerifier.verify(body, h.updated("x-vatly-signature", "sha256=" + "0" * 64), secret, now).isLeft)

  private def camel(raw: String): String =
    val parts = raw.split("_")
    parts.head + parts.tail.map(_.capitalize).mkString

  private def properties(value: Product): Map[String, Any] =
    value.productElementNames.zip(value.productIterator).toMap

  private def compare(expected: Any, actual: Any): Unit = actual match
    case Some(value) => compare(expected, value)
    case None | Json.Null => require(expected == null)
    case value: Instant => require(Instant.parse(expected.toString) == value)
    case value: UUID => require(value.toString == expected)
    case value: SourceStatus => require(value.toString.toLowerCase(Locale.ROOT) == expected)
    case value: SubmissionStatus => require(value.toString.toLowerCase(Locale.ROOT) == expected)
    case value: BigDecimal => require(value == BigDecimal(expected.toString))
    case Json.Text(v) => require(expected == v)
    case Json.Number(v) => compare(expected, v)
    case Json.Bool(v) => require(expected == v)
    case Json.Obj(v) => compare(expected, v)
    case Json.Arr(v) => compare(expected, v)
    case values: Map[?, ?] =>
      val map = values.asInstanceOf[Map[String, Any]]
      val keys = obj(expected)
      require(keys.keySet == map.keySet)
      keys.foreach((key, value) => compare(value, map(key)))
    case values: Vector[?] =>
      val items = array(expected)
      require(items.size == values.size)
      items.zip(values).foreach((left, right) => compare(left, right))
    case record: Product =>
      val map = record match
        case detail: DeliveryDetail => properties(detail) ++ properties(detail.delivery)
        case rate: OtherRate => properties(rate).updated("type", rate.rateType)
        case other => properties(other)
      obj(expected).foreach((key, value) => compare(value, map(camel(key))))
      record match
        case vat: VatResult => require(obj(expected).get("consultation_number") == vat.consultationNumber)
        case _ => ()
    case primitive => require(expected == primitive)
