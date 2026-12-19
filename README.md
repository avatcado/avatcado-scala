# Avatcado for Scala

<img src="https://www.avatcado.com/logo-512.png" width="64" height="64" alt="" />

[![CI](https://github.com/avatcado/avatcado-scala/actions/workflows/ci.yml/badge.svg)](https://github.com/avatcado/avatcado-scala/actions/workflows/ci.yml) ![Scala 3](https://img.shields.io/badge/Scala-3-126544) [![MIT](https://img.shields.io/badge/license-MIT-126544)](LICENSE)

Validate VAT, Australian GST and EORI numbers, get VAT rates, submit checks for delivery and verify incoming webhooks. Scala case classes and enums model the response. HTTP operations return `Future[Either[AvatcadoError, Response[A, M]]]`. A completed check with `valid = false` is a `Right`.

[API docs](https://docs.avatcado.com) · [Examples](examples) · [Contributing](CONTRIBUTING.md) · [Security](SECURITY.md)

## Install

The **0.1.0 candidate** targets Scala 3 on JDK 17 or newer. It is built with Scala 3.3.8 LTS. Clean consumers have passed on Scala 3.3.8 and 3.8.4 with JDK 21. Publication to the Avatcado Maven repository is pending. See [the build guide](CONTRIBUTING.md) to use the local candidate.

After publication, add the resolver and library to `build.sbt`. The repository is public and requires no credentials.

```scala
resolvers += "Avatcado" at "https://www.avatcado.com/maven"
libraryDependencies += "com.avatcado" %% "avatcado-scala" % "0.1.0"
```

The single package brings in the Avatcado JVM core and Jackson Core. The core owns HTTP, authentication, retries, deadlines, tracing and raw webhook signatures. Application code uses Scala types. The [Cats Effect integration](examples/effects/src/main/scala/Effects.scala) is optional.

## Try a checkout offline

`AvatcadoMock().vat("DE111111111").valid().client` creates a real client with a synthetic transport. Pass it to this [checkout service](examples/checkout/src/main/scala/Checkout.scala). The full example runs positive and negative checks, a malformed number, a temporary outage and a signed callback.

```scala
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
```

For an application server, create a reusable `AvatcadoClient(apiKey = sys.env("AVATCADO_API_KEY"))` and inject it into the service. Keep keys on the server. Test keys return synthetic checks. Asynchronous submissions require a paid live account with an enabled HTTPS receiver.

## Choose a check

| Service | Operations | Result |
| --- | --- | --- |
| `client.vat` | `validate(number)`, `validateBatch(numbers)` | Direct VAT or GST answers. Batches preserve order, repeated numbers and mixed outcomes. |
| `client.vat` | `submit(number)`, `submitBatch(numbers)` | Queued jobs. The HTTP correlation ID and the job ID are distinct. |
| `client.eori` | `validate(number)` | EU and UK customs checks. Use `cache = Some(false)` for a fresh answer. |
| `client.rates` | `list()`, `get("NL")` | Standard and additional rates as decimal percentages. |
| `client.webhooks` | `getConfig()`, `setConfig(url, enabled)`, `deleteConfig()` | The secret and URL are sensitive. Omitting `enabled` enables delivery. |
| `client.webhooks` | `test()`, `replayDelivery(id)` | Inspect the receiver's `success` flag even when the API call succeeds. Replays use the current receiver. |
| `client.webhooks` | `listDeliveries(limit, cursor, status)`, `getDelivery(id)` | Page using `nextCursor`. The detail record retains original request headers and typed JSON. |

Pass optional arguments by name, such as `client.vat.validate("DE111111111", requesterVatNumber = Some("NL111111111B01"), cache = Some(true), fallback = Some(false))`. Omitting a flag delegates to the API. Supplying a requester normally disables both cache and fallback. A registry can withhold company data or a consultation number. Both are `Option` values.

Check `meta.sourceStatus`, `meta.cached` and `meta.stale` before relying on an answer. `SourceStatus.Fallback` denotes a national register response. The absence of a fresh answer must never be treated as an invalid registration.

Synchronous batches accept up to 50 entries. Match `BatchItem.Checked` and `BatchItem.Failed` separately. Completed negative answers count as successes. A queued batch accepts up to 200 entries on Pro and 1,000 on Business. Inspect inline rejections. An entirely rejected batch has `batchId = None` and sends no event.

## Errors, deadlines and cancellation

Pattern-match `AvatcadoError` for authentication, permissions, invalid input, throttling, missing resources, upstream outages, timeouts, network errors, malformed replies, cancellations and webhook failures. The structured `problem` holds API context and optional retry details. Incomplete batches and inconsistent source or cache information return `Left(AvatcadoError.InvalidResponse(...))`. Check for a live source before relying on an answer as fresh. Treat the message and identifiers as sensitive.

A reusable client accepts `timeout`, `totalTimeout`, `maxRetries` and `maxRetryDelay`. Defaults are ten seconds per attempt, thirty seconds total, zero retries and five seconds maximum delay. Safe reads may retry network failures, timeouts and HTTP 502, 503 or 504. Writes repeat only after a structured pre-dispatch burst refusal. The client stops if the required wait exceeds the cap or remaining budget. A lost response to a submitted job or replay can still mean the server acted.

Create a `Cancellation()` and use `client.withCancellation(token)` for one or more requests. Calling `token.cancel()` aborts active HTTP calls and waiting retries and returns `Left(AvatcadoError.Cancelled)` through their futures. Use `withRequestId("checkout-42")` for a private correlation ID. `onAttempt` exposes the operation template, status, duration and retry decision without customer query parameters.

A custom `Transport` receives authenticated requests. An exception thrown before it returns a `Future` follows the same retry rules as a failed future. It must honor the cancellation signal, send each request at most once and refuse redirects. Keep credentials, raw body data, identifiers and signatures out of logs and metric tags.

## Receive signed webhooks

Use `WebhookVerifier.verify(rawBytes, headers, secret)` before parsing a request. Supply the original bytes and reject duplicate headers before flattening them. A local HMAC check authenticates the timestamp and body within five minutes. Tests can pass a fixed `now` and a tolerance from zero to five minutes.

Match `WebhookEvent.Test`, `Completed`, `Failed` and `BatchCompleted`. Use the signed `eventKey` for durable deduplication. Test events have no job key. The [receiver example](examples/checkout/src/main/scala/Receiver.scala) rejects tampering and remembers recent jobs in memory. Persist the key and enqueue work in one durable transaction across application instances.

## Offline testing and compatibility

Use `AvatcadoMock` to queue `valid()`, `invalid()`, `malformed()` or `unavailable()` answers for VAT and EORI numbers. For other endpoints use `respond(method, path, HttpReply.json(status, body))`. Call `verify()` at the end of the scenario to fail on missing or unexpected attempts.

The Scala 0.1.0 candidate depends on `com.avatcado:avatcado-jvm-core:0.1.0`. The client and JVM core resolve from the Avatcado repository. Standard Scala and Jackson dependencies come from Maven Central. Its public models remain independent of Java, Kotlin, Spring and effect frameworks. Only promote a core version after all supported clients pass. The first release has no verified earlier registry baseline.

Patch releases preserve existing signatures. Additive features use minor releases. Breaking changes require an explicit migration guide and a major release after 1.0, or a minor release before 1.0. Announce deprecations with a replacement and keep the old API through at least one later minor version before removing it at a documented breaking boundary.

Maintained by Remco de Jongh under the [MIT license](LICENSE).
