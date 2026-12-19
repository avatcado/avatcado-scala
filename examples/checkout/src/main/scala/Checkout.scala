package example

import com.avatcado.scalasdk.*
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*

enum Decision:
  case Verified, Unregistered, CorrectFormat, RetryLater, Review

final class Checkout(client: AvatcadoClient)(using ExecutionContext):
  def check(number: String): Future[Decision] =
    client.vat.validate(number).map {
      case Right(answer) if answer.meta.stale || answer.meta.sourceStatus != SourceStatus.Live => Decision.Review
      case Right(answer) if answer.data.valid => Decision.Verified
      case Right(_) => Decision.Unregistered
      case Left(AvatcadoError.InvalidRequest(problem)) if problem.code == "invalid_vat_format" => Decision.CorrectFormat
      case Left(AvatcadoError.Unavailable(_) | AvatcadoError.Network(_) |
                AvatcadoError.Timeout(_) | AvatcadoError.RateLimited(_)) => Decision.RetryLater
      case Left(_) => Decision.Review
    }

object Checkout:
  def main(args: Array[String]): Unit =
    given ExecutionContext = ExecutionContext.global
    val examples = Vector("valid", "invalid", "malformed", "outage")
    val selected = if args.isEmpty then examples else args.toVector
    selected.foreach { scenario =>
      val mock = AvatcadoMock()
      val (number, expected) = scenario match
        case "valid" =>
          mock.vat("DE111111111").valid()
          ("DE111111111", Decision.Verified)
        case "invalid" =>
          mock.vat("DE000000000").invalid()
          ("DE000000000", Decision.Unregistered)
        case "malformed" =>
          mock.vat("DE123").malformed()
          ("DE123", Decision.CorrectFormat)
        case "outage" =>
          mock.vat("DE999999999").unavailable()
          ("DE999999999", Decision.RetryLater)
        case _ => throw new IllegalArgumentException("Use valid, invalid, malformed or outage")
      // Blocking is restricted to this command line entry point.
      val decision = Await.result(new Checkout(mock.client).check(number), 5.seconds)
      require(decision == expected)
      mock.verify()
      println(f"$scenario%-12s $decision")
    }
    Receiver.verifyExample()
