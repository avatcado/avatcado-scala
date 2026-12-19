package example

import cats.effect.{IO, IOApp}
import com.avatcado.scalasdk.*
import scala.concurrent.{ExecutionContext, Promise}
import scala.concurrent.duration.*

object Effects extends IOApp.Simple:
  /** A fresh token per evaluation lets fiber cancellation stop an in-flight call or retry delay. */
  def invoke[A](client: AvatcadoClient)(request: AvatcadoClient => Call[A]): IO[Result[A]] =
    IO.async[Result[A]] { done =>
      IO {
        val token = Cancellation()
        request(client.withCancellation(token)).onComplete(result => done(result.toEither))(using ExecutionContext.parasitic)
        Some(IO(token.cancel()).void)
      }
    }

  def run: IO[Unit] =
    val mock = AvatcadoMock().vat("DE111111111").valid()
    val started = Promise[Unit]()
    val stopped = Promise[Unit]()
    val pending = AvatcadoClient("avat_test_sdk_fixture", transport = Some { (_, token) =>
      token.onCancel(() => stopped.trySuccess(()))
      started.trySuccess(())
      Promise[HttpReply]().future
    })
    for
      result <- invoke(mock.client)(_.vat.validate("DE111111111"))
      _ <- IO(require(result.exists(_.data.valid)))
      _ <- IO(mock.verify())
      fiber <- invoke(pending)(_.rates.list()).start
      _ <- IO.fromFuture(IO(started.future)).timeout(3.seconds)
      _ <- fiber.cancel
      _ <- IO.fromFuture(IO(stopped.future)).timeout(3.seconds)
      _ <- IO.println("Cats Effect registration and cancellation passed")
    yield ()
