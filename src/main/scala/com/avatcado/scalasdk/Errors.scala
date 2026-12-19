package com.avatcado.scalasdk

import java.time.Instant

/** One invalid request field. Avoid logging its message or the supplied value. */
final case class FieldError(field: String, message: String) extends Redacted

/** Failure information is available explicitly. No untrusted text is interpolated into logs. */
final case class Problem(
    code: String,
    status: Int = 0,
    requestId: Option[String] = None,
    validationId: Option[String] = None,
    retryable: Boolean = false,
    rateLimit: RateLimit = RateLimit(),
    message: Option[String] = None,
    docsUrl: Option[String] = None,
    vatNumber: Option[String] = None,
    requesterVatNumber: Option[String] = None,
    eoriNumber: Option[String] = None,
    plan: Option[String] = None,
    limit: Option[Int] = None,
    resetsAt: Option[Instant] = None,
    upgradeUrl: Option[String] = None,
    details: Vector[FieldError] = Vector.empty
) extends Redacted

/** Typed failure channel. A transport or upstream failure is never interpreted as an invalid number. */
enum AvatcadoError(val problem: Problem) extends Redacted:
  case Authentication(detail: Problem) extends AvatcadoError(detail)
  case Permission(detail: Problem) extends AvatcadoError(detail)
  case InvalidRequest(detail: Problem) extends AvatcadoError(detail)
  case NotFound(detail: Problem) extends AvatcadoError(detail)
  case RateLimited(detail: Problem) extends AvatcadoError(detail)
  case Unavailable(detail: Problem) extends AvatcadoError(detail)
  case Network(detail: Problem) extends AvatcadoError(detail)
  case Timeout(detail: Problem) extends AvatcadoError(detail)
  case InvalidResponse(detail: Problem) extends AvatcadoError(detail)
  case Api(detail: Problem) extends AvatcadoError(detail)
  case Cancelled extends AvatcadoError(Problem("cancelled"))
  case InvalidArgument extends AvatcadoError(Problem("invalid_argument"))
  case InvalidWebhook extends AvatcadoError(Problem("invalid_webhook"))

  def code: String = problem.code
  def requestId: Option[String] = problem.requestId
  def status: Int = problem.status
  def rateLimit: RateLimit = problem.rateLimit
  def retryable: Boolean = problem.retryable
