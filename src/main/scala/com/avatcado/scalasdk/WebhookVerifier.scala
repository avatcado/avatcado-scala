package com.avatcado.scalasdk

import java.time.{Duration, Instant}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** Local verification with no client, API key or HTTP request required. */
object WebhookVerifier:
  /**
   * Authenticate the exact body bytes before parsing the event. Reject duplicate HTTP headers before flattening.
   * The maximum replay window is five minutes in either direction. For durable deduplication persist eventKey.
   */
  def verify(
      body: Array[Byte],
      headers: Map[String, String],
      secret: String,
      now: Instant = Instant.now(),
      tolerance: FiniteDuration = 5.minutes
  ): Result[WebhookEvent] =
    try
      val verified = com.avatcado.core.WebhookVerifier.verify(
        body, headers.asJava, secret, now, Duration.ofNanos(tolerance.toNanos))
      Right(Decoder.event(verified))
    catch case NonFatal(_) => Left(AvatcadoError.InvalidWebhook)
