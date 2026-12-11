package com.anectico.example

import android.app.Activity
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Button
import android.widget.TextView
import com.anectico.sdk.Anectico
import com.anectico.sdk.AnecticoLogLevel
import com.anectico.sdk.AnecticoOptions
import com.anectico.sdk.ErrorCaptureOptions
import com.anectico.sdk.okhttp.AnecticoInterceptor
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private val scope = MainScope()
    private val httpClient =
        OkHttpClient
            .Builder()
            .addInterceptor(AnecticoInterceptor())
            .build()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val config = resolveConfig(prefs)
        val statusText = findViewById<TextView>(R.id.statusText)

        if (config.apiKey.isBlank()) {
            statusText.text = "No apiKey configured — pass -e apiKey an_... on first launch"
            Log.e(TAG, "no apiKey configured; Anectico.configure skipped")
        } else {
            Anectico.configure(
                applicationContext,
                AnecticoOptions(config.apiKey) {
                    captureApiKey = config.captureApiKey
                    endpoint = config.endpoint
                    environment = ENVIRONMENT
                    release = RELEASE
                    serviceName = SERVICE_NAME
                    logLevel = AnecticoLogLevel.DEBUG
                },
            )
            statusText.text = "configured: endpoint=${config.endpoint} distinctId=${Anectico.distinctId}"
            Log.i(TAG, "Anectico.configure done; endpoint=${config.endpoint}")
        }

        wireButtons()

        val scenario = intent.getStringExtra(EXTRA_SCENARIO)
        if (scenario == SCENARIO_SPINE) {
            val distinctId = intent.getStringExtra(EXTRA_DISTINCT_ID) ?: "example-android-${System.currentTimeMillis()}"
            io.execute { runScenario(distinctId) }
        }
    }

    private fun wireButtons() {
        findViewById<Button>(R.id.btnIdentify).setOnClickListener {
            Anectico.identify("manual-user-${System.currentTimeMillis()}", mapOf("plan" to "manual"))
        }
        findViewById<Button>(R.id.btnCapture).setOnClickListener {
            Anectico.capture("manual.button_tap", mapOf("source" to "button"))
        }
        findViewById<Button>(R.id.btnScreen).setOnClickListener {
            Anectico.screen("ManualScreen")
        }
        findViewById<Button>(R.id.btnBreadcrumb).setOnClickListener {
            Anectico.addBreadcrumb("ui", "manual breadcrumb tap")
        }
        findViewById<Button>(R.id.btnHttpCall).setOnClickListener {
            io.execute { callBackend() }
        }
        findViewById<Button>(R.id.btnHandledError).setOnClickListener {
            Anectico.captureError(RuntimeException("manual handled error"))
        }
        findViewById<Button>(R.id.btnCrash).setOnClickListener {
            throw DemoCrashException("manual-crash")
        }
        findViewById<Button>(R.id.btnFlush).setOnClickListener {
            scope.launch { Anectico.flush() }
        }
    }

    private fun runScenario(distinctId: String) {
        Log.i(TAG, "scenario spine start distinctId=$distinctId")
        Anectico.identify(distinctId, mapOf("plan" to "demo"))
        Anectico.addBreadcrumb("navigation", "opened app")
        Anectico.addBreadcrumb("ui", "viewed cart")
        Anectico.addBreadcrumb("ui", "tapped checkout")
        Anectico.capture("demo.cart_added", mapOf("item" to "widget", "cart_size" to 3, "price" to 29.99))
        Anectico.screen("Checkout")
        callBackend()
        Anectico.captureError(
            RuntimeException("anectico-demo-handled-error"),
            ErrorCaptureOptions { tags = mapOf("scenario" to "spine") },
        )
        scope.launch {
            Anectico.flush()
            Log.i(TAG, "scenario spine flush attempt finished; crashing in ${CRASH_DELAY_MS}ms")
            Handler(Looper.getMainLooper()).postDelayed({
                throw DemoCrashException(CRASH_MESSAGE)
            }, CRASH_DELAY_MS)
        }
    }

    private fun callBackend() {
        val request =
            Request
                .Builder()
                .url(BACKEND_URL)
                .get()
                .build()
        runCatching {
            httpClient.newCall(request).execute().use { response ->
                Log.i(TAG, "backend call ${response.code} $BACKEND_URL")
            }
        }.onFailure { Log.e(TAG, "backend call failed", it) }
    }

    private data class Config(
        val endpoint: String,
        val apiKey: String,
        val captureApiKey: String?,
    )

    private fun resolveConfig(prefs: SharedPreferences): Config {
        val endpoint =
            intent.getStringExtra(EXTRA_ENDPOINT)
                ?: prefs.getString(PREF_ENDPOINT, null)
                ?: DEFAULT_ENDPOINT
        val apiKey = intent.getStringExtra(EXTRA_API_KEY) ?: prefs.getString(PREF_API_KEY, null) ?: ""
        val captureApiKey = intent.getStringExtra("captureApiKey") ?: prefs.getString("captureApiKey", null)
        prefs
            .edit()
            .putString(PREF_ENDPOINT, endpoint)
            .putString(PREF_API_KEY, apiKey)
            .putString("captureApiKey", captureApiKey)
            .apply()
        return Config(endpoint, apiKey, captureApiKey)
    }

    companion object {
        private const val TAG = "AnecticoExample"
        private const val PREFS_NAME = "anectico_example_prefs"
        private const val PREF_ENDPOINT = "endpoint"
        private const val PREF_API_KEY = "apiKey"
        private const val EXTRA_ENDPOINT = "endpoint"
        private const val EXTRA_API_KEY = "apiKey"
        private const val EXTRA_SCENARIO = "scenario"
        private const val EXTRA_DISTINCT_ID = "distinctId"
        private const val SCENARIO_SPINE = "spine"
        private const val DEFAULT_ENDPOINT = "http://10.0.2.2:4318"
        private const val BACKEND_URL = "http://10.0.2.2:8777/checkout"
        private const val ENVIRONMENT = "dev"
        private const val RELEASE = "demo@1.0.0"
        private const val SERVICE_NAME = "com.anectico.example"
        private const val CRASH_DELAY_MS = 3_000L
        private const val CRASH_MESSAGE = "anectico-demo-crash"
    }
}

private class DemoCrashException(
    message: String,
) : RuntimeException(message)
