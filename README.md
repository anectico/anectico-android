# Anectico Android SDK

Person-centric observability for Android: one `distinct_id` across product events, logs, errors and
crashes, so every signal resolves to one person. Kotlin, minSdk 24, no runtime dependencies beyond
the Kotlin standard library.

- [Android setup guide](https://anectico.com/docs/instrument/android)
- [Complete Android SDK reference](https://anectico.com/docs/reference/android-sdk)
- [Mobile capabilities and limitations](https://anectico.com/docs/instrument/mobile)

## Install

```kotlin
dependencies {
    implementation("com.anectico:anectico-android:1.0.0")
    // Optional, for the OkHttp interceptor (OkHttp 4.x or later):
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
```

Do not add this artifact to an app that uses the Anectico React Native or Flutter package: those
already include the SDK, and the two copies would clash.

## Configure

```kotlin
class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Anectico.configure(
            this,
            AnecticoOptions(BuildConfig.ANECTICO_INGEST_KEY) {
                captureApiKey = BuildConfig.ANECTICO_CAPTURE_API_KEY
                environment = "production"
                release = "com.acme.shop@2.4.1+241"
            },
        )
    }
}
```

`apiKey` is a project-bound `native_ingest` key (`ingest:write`); `captureApiKey` is a separate
`mobile_capture` key (`analytics:write`). Every request goes to the host for the region in your key
prefix; set `endpoint` only to route through your own proxy. `environment` and `release` are not
sent when you leave them unset.

From Java, chain the builder:
`new AnecticoOptions.Builder(apiKey).captureApiKey(key).environment("production").build()`. Invalid options and setup failures both throw `AnecticoConfigurationException`.

## Use

```kotlin
Anectico.identify("user_8842", mapOf("plan" to "pro"))
Anectico.capture("checkout_started", mapOf("cart_size" to 3))
Anectico.screen("Checkout")

try {
    checkout()
} catch (error: Exception) {
    Anectico.captureError(error, ErrorCaptureOptions { tags = mapOf("screen" to "checkout") })
}

lifecycleScope.launch {
    val result = Anectico.flush()
    Log.i("app", "product events: ${result.productEvents.status}")
}

// On logout:
Anectico.reset()
// When analytics consent is withdrawn, and when it is given again:
Anectico.optOut()
Anectico.optIn()
```

`capture`, `screen`, `identify` and `group` return the message id; pass
`CaptureOptions(messageId = id)` as the last argument to choose it yourself. `flush`, `shutdown`
(which returns the final `FlushResult`), `flags.reload`, `surveys.offers` and survey offer actions
are `suspend` functions; the SDK does not depend on kotlinx-coroutines, so call them from your own
scope.

Remote flags and headless surveys use one `client_delivery` key (`deliveryApiKey`) and your
`projectId`; see the [reference](https://anectico.com/docs/reference/android-sdk#remote-flags).
Native replay is experimental and needs `@OptIn(ExperimentalReplayApi::class)`.

## Compatibility

Option and result types are plain classes, so new options and fields are additive. Status, reason
and outcome values are final classes over a string `value` and can gain values in a minor release;
keep an `else` branch when you switch over them. Replay APIs marked `@ExperimentalReplayApi` can
change in a minor release.

## Security

See [SECURITY.md](SECURITY.md) to report a vulnerability.

## License

MIT. See [LICENSE](LICENSE).
