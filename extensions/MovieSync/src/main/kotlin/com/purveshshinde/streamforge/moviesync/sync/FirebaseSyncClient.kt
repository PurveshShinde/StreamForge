package com.purveshshinde.streamforge.moviesync.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

class FirebaseSyncClient {

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val BACKOFF_BASE_MS = 1000L
        private const val BACKOFF_MAX_MS = 15000L
    }

    sealed class SseEvent {
        data class Put(val path: String, val rawJson: Any?) : SseEvent()
        data class Patch(val path: String, val data: JSONObject) : SseEvent()
        object KeepAlive : SseEvent()
        data class Cancelled(val reason: String) : SseEvent()
        data class AuthRevoked(val reason: String) : SseEvent()
    }

    private val restClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val sseClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile
    private var sseJob: Job? = null

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    var isSseConnected: Boolean = false
        private set

    @Volatile
    var lastNetworkActivityMs: Long = 0L
        private set

    @Volatile
    var lastAppEventMs: Long = 0L
        private set

    fun isHealthy(nowMs: Long = System.currentTimeMillis(), staleThresholdMs: Long = 45_000L): Boolean {
        return isSseConnected && lastNetworkActivityMs > 0L && (nowMs - lastNetworkActivityMs) <= staleThresholdMs
    }

    suspend fun getJson(url: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).get().build()
        restClient.newCall(req).execute().use { res ->
            res.code to (res.body?.string().orEmpty())
        }
    }

    suspend fun getJsonWithEtag(url: String): Triple<Int, String, String?> = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(url)
            .header("X-Firebase-ETag", "true")
            .get()
            .build()
        restClient.newCall(req).execute().use { res ->
            Triple(res.code, res.body.string(), res.header("ETag"))
        }
    }

    suspend fun putJson(url: String, jsonBody: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).put(jsonBody.toRequestBody(JSON_MEDIA_TYPE)).build()
        restClient.newCall(req).execute().use { res ->
            res.code to res.body.string()
        }
    }

    suspend fun putJsonWithEtag(url: String, jsonBody: String, etag: String?): Triple<Int, String, String?> =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder()
                .url(url)
                .header("X-Firebase-ETag", "true")
                .put(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
            if (!etag.isNullOrBlank()) {
                builder.header("If-Match", etag)
            }
            restClient.newCall(builder.build()).execute().use { res ->
                Triple(res.code, res.body.string(), res.header("ETag"))
            }
        }

    suspend fun patchJson(url: String, jsonBody: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).patch(jsonBody.toRequestBody(JSON_MEDIA_TYPE)).build()
        restClient.newCall(req).execute().use { res ->
            res.code to (res.body?.string().orEmpty())
        }
    }

    suspend fun postJson(url: String, jsonBody: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).post(jsonBody.toRequestBody(JSON_MEDIA_TYPE)).build()
        restClient.newCall(req).execute().use { res ->
            res.code to (res.body?.string().orEmpty())
        }
    }

    suspend fun delete(url: String): Int = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).delete().build()
        restClient.newCall(req).execute().use { it.code }
    }

    fun startStream(
        scope: CoroutineScope,
        streamUrl: String,
        onConnected: () -> Unit,
        onReconnecting: () -> Unit,
        onEvent: (SseEvent) -> Unit,
        onFatalError: (String) -> Unit,
    ) {
        stopStream()
        sseJob = scope.launch(Dispatchers.IO) {
            var attempt = 0
            while (isActive) {
                if (attempt > 0) {
                    onReconnecting()
                    val delayMs = (BACKOFF_BASE_MS shl (attempt - 1).coerceAtMost(4)).coerceAtMost(BACKOFF_MAX_MS)
                    delay(delayMs)
                }

                val req = Request.Builder()
                    .url(streamUrl)
                    .header("Accept", "text/event-stream")
                    .header("Cache-Control", "no-cache")
                    .get()
                    .build()

                val call = sseClient.newCall(req)
                activeCall = call
                var shouldStop = false

                try {
                    call.execute().use { response ->
                        if (!response.isSuccessful) {
                            val code = response.code
                            if (code == 401 || code == 403 || code == 404) {
                                onFatalError("Firebase stream rejected (HTTP $code)")
                                shouldStop = true
                            }
                            return@use
                        }

                        attempt = 0
                        isSseConnected = true
                        lastNetworkActivityMs = System.currentTimeMillis()
                        onConnected()

                        val stream = response.body.byteStream()
                        val reader = BufferedReader(InputStreamReader(stream, Charsets.UTF_8))
                        var currentEvent = "message"
                        val dataBuf = StringBuilder()

                        while (isActive) {
                            val line = reader.readLine() ?: break
                            lastNetworkActivityMs = System.currentTimeMillis()
                            when {
                                line.startsWith(":") -> {
                                    // SSE keep-alive comment: refreshes network activity without triggering app events
                                }
                                line.isEmpty() -> {
                                    if (dataBuf.isNotEmpty()) {
                                        val payload = dataBuf.toString().trim()
                                        dataBuf.setLength(0)
                                        val event = parseSseEvent(currentEvent, payload)
                                        if (event != null) {
                                            if (event is SseEvent.Put || event is SseEvent.Patch) {
                                                lastAppEventMs = System.currentTimeMillis()
                                            }
                                            onEvent(event)
                                            if (event is SseEvent.Cancelled || event is SseEvent.AuthRevoked) {
                                                shouldStop = true
                                                break
                                            }
                                        }
                                    }
                                    currentEvent = "message"
                                }
                                line.startsWith("event:") -> {
                                    currentEvent = line.removePrefix("event:").trim()
                                }
                                line.startsWith("data:") -> {
                                    if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                                    dataBuf.append(line.removePrefix("data:").trim())
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Network interruption; retry with backoff unless cancelled
                } finally {
                    isSseConnected = false
                    activeCall = null
                }

                if (shouldStop || !isActive) break
                attempt++
            }
        }
    }

    fun stopStream() {
        isSseConnected = false
        runCatching { activeCall?.cancel() }
        activeCall = null
        sseJob?.cancel()
        sseJob = null
    }

    private fun parseSseEvent(eventName: String, dataStr: String): SseEvent? {
        return when (eventName) {
            "keep-alive" -> SseEvent.KeepAlive
            "cancel" -> SseEvent.Cancelled(dataStr.ifBlank { "Stream cancelled by Firebase" })
            "auth_revoked" -> SseEvent.AuthRevoked(dataStr.ifBlank { "Firebase auth revoked" })
            "put" -> runCatching {
                val obj = JSONObject(dataStr)
                val path = obj.optString("path", "/")
                val rawData = if (obj.isNull("data")) null else obj.get("data")
                SseEvent.Put(path, rawData)
            }.getOrNull()
            "patch" -> runCatching {
                val obj = JSONObject(dataStr)
                val path = obj.optString("path", "/")
                val dataObj = obj.optJSONObject("data") ?: JSONObject()
                SseEvent.Patch(path, dataObj)
            }.getOrNull()
            else -> null
        }
    }
}
