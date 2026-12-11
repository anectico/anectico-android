# Changelog

All notable changes to the Anectico Android SDK are recorded here. The SDK follows
[Semantic Versioning](https://semver.org/); after 1.0.0, a breaking change to the public API needs a
new major version.

## 1.0.0

First public release.

- Published as `com.anectico:anectico-android` (package `com.anectico.sdk`), Kotlin, minSdk 24, with
  explicit API mode. Java is supported: builders are fluent (`Builder.captureApiKey(...)` returns the
  builder), the Kotlin DSL functions live in the `AnecticoDsl` class, status and reason types have
  ordinary getters and constants, `flushIntervalMillis` and `DeliveryFailure.retryAfterMillis` give
  durations in milliseconds, and `FlagsClient.boolean` is `readBoolean` from Java.
- `Anectico.configure(context, options)` with `AnecticoOptions` built through a Kotlin DSL or
  `AnecticoOptions.Builder`. Invalid options and setup failures both throw
  `AnecticoConfigurationException`. The ingest host is derived from the key prefix, and `endpoint`
  overrides it for every request.
- Separate keys for ingest, capture, remote delivery (flags and surveys) and experimental replay.
- `identify`, `group`, `capture`, `screen`, `reset`, `optOut` and `optIn`, plus `distinctId` and
  `sessionId`. `environment` and `release` are sent only when set. `capture`, `screen`, `identify`
  and `group` return the message id and take a trailing `CaptureOptions(messageId = ...)` for a
  caller-chosen id. After `configure`, an empty event name, distinct id or group reports a `dropped`
  outcome with reason `invalid_event` for the returned id.
- `suspend fun flush(): FlushResult` and `suspend fun shutdown(): FlushResult`; every later
  `shutdown` returns the same final result.
- Logs (`captureLog`, which returns the log id or `null` when the record was not accepted), errors and
  crashes (`captureError`, `captureMessage` with `ErrorCaptureOptions`, breadcrumbs, user context,
  `errorsSampleRate`; `ErrorCaptureResult.reason` is an `ErrorCaptureReason`), agent runs (`end()`
  returns `false` when nothing was recorded) and backend trace propagation.
- The diagnostics level type is `AnecticoLogLevel`.
- An OkHttp interceptor and `AnecticoPropagation.apply` that keep a `traceparent` the app already set.
- Remote feature flags (`Anectico.flags`) and headless surveys (`Anectico.surveys`). Results carry a
  `DeliveryStatus`; only invalid arguments throw. `FlagsClient.bootstrap` is a plain (non-suspend)
  call. Flag payloads are `Map`, `List`, `String`, `Boolean`, `Long`, `Double` or `null`.
- Automatic lifecycle events: `$app_backgrounded` and foreground tracking, with a flush on
  background and periodic flushing.
- Reliable delivery: a persisted queue, exponential retry backoff with jitter that honours
  `Retry-After`, and a delivery-error callback that fires with reason `unreachable` after repeated
  sends with no HTTP response.
- Delivery diagnostics through `onEventOutcome`, `onDeliveryError` and `stats()`; every
  `AnalyticsStats` counter is a `Long`.
- Opting out drops queued events and stops flag requests for the person.
- Status, reason and outcome values are final classes wrapping a string `value`, with constants for
  the known values, so new values are not breaking changes.
- Native session replay is experimental and requires `@OptIn(ExperimentalReplayApi::class)`.
- An event refused as `invalid_event` says why: the event outcome carries `field` (the path of the
  refused input, never its value) and `rule` (the broken rule in lower case, such as
  `disallowed_characters`); both are empty for every other outcome. The capture acknowledgement
  decoder ignores fields it does not know, so a newer server can add them.
- Flag evaluation and survey delivery retries back off exponentially: one second, doubling per
  consecutive failure up to 60 seconds, plus up to half again of jitter; a `Retry-After` hint
  (counted up to 60 seconds) lengthens the wait but never shortens it.
