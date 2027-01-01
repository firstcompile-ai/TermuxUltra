package com.termuxultra.jarvis.config

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Verifies the user's Gemini API key against the live REST endpoint using x-goog-api-key header
 * (never embedding the key in query parameters so it cannot leak in HTTP logs).
 */
object GeminiConnectionTester {

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    suspend fun test(apiKey: String, modelId: String): ConnectionTestResult = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        val cleanModel = modelId.trim().removePrefix("models/")
        if (cleanKey.isBlank()) {
            return@withContext ConnectionTestResult(
                ok = false,
                statusCode = 0,
                modelId = cleanModel,
                displayName = "",
                latencyMs = 0,
                message = "API key is empty"
            )
        }

        val url = "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel"
        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", cleanKey)
            .get()
            .build()

        val start = SystemClock.elapsedRealtime()
        try {
            client.newCall(request).execute().use { resp ->
                val latency = SystemClock.elapsedRealtime() - start
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val json = JSONObject(body)
                    val displayName = json.optString("displayName", cleanModel)
                    val resolvedName = json.optString("name", "models/$cleanModel").removePrefix("models/")
                    ConnectionTestResult(
                        ok = true,
                        statusCode = resp.code,
                        modelId = resolvedName,
                        displayName = displayName,
                        latencyMs = latency,
                        message = "Connected"
                    )
                } else {
                    val errMsg = try {
                        JSONObject(body).optJSONObject("error")?.optString("message").orEmpty()
                    } catch (_: Exception) {
                        ""
                    }.ifBlank { "HTTP ${resp.code} ${resp.message}" }
                    ConnectionTestResult(
                        ok = false,
                        statusCode = resp.code,
                        modelId = cleanModel,
                        displayName = "",
                        latencyMs = latency,
                        message = JarvisSecretsStore.redactStatic(errMsg).take(180)
                    )
                }
            }
        } catch (e: Exception) {
            val latency = SystemClock.elapsedRealtime() - start
            ConnectionTestResult(
                ok = false,
                statusCode = -1,
                modelId = cleanModel,
                displayName = "",
                latencyMs = latency,
                message = JarvisSecretsStore.redactStatic(e.message ?: e.javaClass.simpleName).take(180)
            )
        }
    }
}
