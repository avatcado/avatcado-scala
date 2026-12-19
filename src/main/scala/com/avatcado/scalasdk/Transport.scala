package com.avatcado.scalasdk

import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.CompletableFuture
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Success}
import scala.util.control.NonFatal

/** A single-use cancellation token. Cancelling it interrupts both HTTP and pending retry delays. */
final class Cancellation:
  private var cancelled = false
  private var next = 0L
  private var callbacks = Map.empty[Long, () => Unit]

  /** Whether cancellation has been requested. */
  def isCancelled: Boolean = synchronized(cancelled)

  /** Cancels each associated request once and returns true for the first caller. */
  def cancel(): Boolean =
    val pending = synchronized {
      if cancelled then None
      else
        cancelled = true
        val current = callbacks
        callbacks = Map.empty
        Some(current)
    }
    pending.foreach(_.values.foreach(run))
    pending.nonEmpty

  /** Invokes a transport's abort hook on cancellation. The returned function removes the hook. */
  def onCancel(callback: () => Unit): () => Unit =
    val registered = synchronized {
      if cancelled then None
      else
        next += 1
        callbacks = callbacks.updated(next, callback)
        Some(next)
    }
    if registered.isEmpty then run(callback)
    () => registered.foreach { id =>
      synchronized { callbacks = callbacks.removed(id) }
    }

  private def run(callback: () => Unit): Unit =
    try callback()
    catch case NonFatal(_) => ()

/** A single authenticated request. Headers, URL and body may include sensitive identifiers. */
final case class HttpRequest(
    method: String,
    url: String,
    headers: Map[String, String],
    body: Vector[Byte],
    timeout: FiniteDuration
) extends Redacted

/** Raw reply from one HTTP exchange. */
final case class HttpReply(status: Int, headers: Map[String, String], body: Vector[Byte]) extends Redacted

object HttpReply:
  /** Convenience factory for offline test fixtures. */
  def json(status: Int, body: String, headers: Map[String, String] = Map.empty): HttpReply =
    HttpReply(status, Map("content-type" -> "application/json") ++ headers, body.getBytes(UTF_8).toVector)

/** Trusted HTTP adapter. Return promptly, send once and never follow redirects. */
trait Transport:
  /** Connect the cancellation hook to the underlying socket or HTTP library. */
  def send(request: HttpRequest, cancellation: Cancellation): Future[HttpReply]

/** A single attempt's safe path template and timing. Keep request IDs out of logs and metric labels. */
final case class Attempt(
    method: String,
    path: String,
    number: Int,
    status: Int,
    code: Option[String],
    requestId: String,
    elapsed: FiniteDuration,
    willRetry: Boolean
) extends Redacted

private[scalasdk] object Bridge:
  import com.avatcado.core as core

  def attempt(value: core.Attempt): Attempt =
    Attempt(value.operation.method, value.operation.path, value.number, value.status,
      Option(value.code), value.requestId, value.elapsed.toNanos.nanos, value.willRetry)

  def transport(custom: Transport): core.Transport = request =>
    val call = new CompletableFuture[core.WireReply]()
    val signal = Cancellation()
    val value = HttpRequest(request.method, request.uri.toString, request.headers.asScala.toMap,
      request.body.toVector, request.timeout.toNanos.nanos)
    call.whenComplete { (_, _) => if call.isCancelled then signal.cancel() }
    // A transport can fail before returning its Future. Route both paths
    // through the core so they share the request ID, deadlines and retry policy.
    try
      custom.send(value, signal).onComplete {
        case Success(reply) =>
          try call.complete(new core.WireReply(reply.status, reply.headers.asJava, reply.body.toArray))
          catch case NonFatal(error) => call.completeExceptionally(error)
        case Failure(error) => call.completeExceptionally(error)
      }(ExecutionContext.parasitic)
    catch case NonFatal(error) => call.completeExceptionally(error)
    call
