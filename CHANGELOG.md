# Changelog

## Unreleased

## 0.1.0

- Added all 14 validation, rates, queue and webhook operations with typed Scala results.
- Added cancellation for active HTTP requests and retries through the JVM core.
- Added local webhook verification, synthetic tests, an offline checkout and a Cats Effect example.
- Preserve request context across synchronous and asynchronous adapter failures. Isolate exceptions in attempt observers.
- Validate source evidence, batch totals and webhook results. Check the JVM core before use and again at gateway handoff.
