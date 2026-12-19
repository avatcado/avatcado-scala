package example

import com.avatcado.scalasdk.*
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import scala.collection.concurrent.TrieMap

/** Pass the exact request bytes and single-valued headers after rejecting duplicates. */
final class Receiver(secret: String, now: () => Instant = () => Instant.now()):
  private val processed = TrieMap.empty[String, Unit]

  def receive(body: Array[Byte], headers: Map[String, String]): Int =
    WebhookVerifier.verify(body, headers, secret, now()) match
      case Left(_) => 400
      case Right(event) =>
        event.eventKey.foreach { key =>
          // In production, persist the key and enqueue work in one durable transaction.
          if processed.putIfAbsent(key, ()).isEmpty then println("Accepted signed job")
        }
        204

  def accepted: Int = processed.size

object Receiver:
  def verifyExample(): Unit =
    val receiver = new Receiver("synthetic-webhook-key-v1", () => Instant.ofEpochSecond(1768478400L))
    val raw = """{"event":"validation.completed","data":{"valid":true,"vat_number":"DE111111111","country_code":"DE","company":{"name":"STUB COMPANY","address":"STUB ADDRESS"},"requested_at":"2026-01-15T12:00:00.000Z"},"meta":{"request_id":"00000000-0000-4000-8000-000000000004","source":"vies","source_status":"live","cached":false,"stale":false},"created_at":"2026-01-15T12:00:00.000Z"}"""
    val headers = Map(
      "X-Avatcado-Signature" -> "sha256=55607bb7dcdd20555b798d932a323a59a54bd4381904d9d0d5f30b71300c33d0",
      "X-Avatcado-Timestamp" -> "1768478400"
    )
    require(receiver.receive(raw.getBytes(UTF_8), headers) == 204)
    require(receiver.receive(raw.getBytes(UTF_8), headers) == 204)
    require(receiver.accepted == 1)
    require(receiver.receive((raw + " ").getBytes(UTF_8), headers) == 400)
