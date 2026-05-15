package com.kafkasl.phonewhisper

import android.os.SystemClock
import android.util.Log
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

object TranscriberClient {
    enum class Provider(val prefValue: String) {
        OPENAI_COMPATIBLE("openai_compatible"),
        ELEVENLABS_SCRIBE_V2("elevenlabs_scribe_v2");

        companion object {
            fun fromPref(value: String?): Provider =
                entries.firstOrNull { it.prefValue == value } ?: OPENAI_COMPATIBLE
        }
    }

    data class Options(
        val provider: Provider = Provider.OPENAI_COMPATIBLE,
        val apiKey: String = "",
        val baseUrl: String = "",
        val languageCode: String = "",
        val noVerbatim: Boolean = true
    )

    data class Result(
        val text: String?,
        val error: String?,
        val statusCode: Int? = null,
        val elapsedMs: Long? = null
    )

    private const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
    private const val ELEVENLABS_TRANSCRIPTION_URL = "https://api.elevenlabs.io/v1/speech-to-text"
    private const val TRANSCRIPTIONS_PATH = "/audio/transcriptions"
    private const val TAG = "PhoneWhisper"

    private val client = OkHttpClient.Builder()
        .eventListenerFactory { call ->
            TimingEventListener(call.request().tag(String::class.java) ?: "unknown")
        }
        .build()

    fun transcriptionUrl(baseUrl: String): String {
        val base = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL }
        return when {
            base.endsWith(TRANSCRIPTIONS_PATH) -> base
            base.endsWith("/v1") -> "$base$TRANSCRIPTIONS_PATH"
            else -> "$base/v1$TRANSCRIPTIONS_PATH"
        }
    }

    fun parseResponse(json: String): Result = try {
        val obj = JSONObject(json)
        when {
            obj.has("text") -> Result(obj.getString("text"), null)
            obj.has("error") -> {
                val error = obj.get("error")
                val message = if (error is JSONObject) {
                    error.optString("message", error.toString())
                } else {
                    error.toString()
                }
                Result(null, message)
            }
            else -> Result(null, "Unknown response")
        }
    } catch (e: Exception) {
        Result(null, e.message ?: "Parse error")
    }

    fun buildRequest(
        audioData: ByteArray,
        options: Options,
        requestId: String
    ): Request {
        val body = when (options.provider) {
            Provider.OPENAI_COMPATIBLE -> MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model", "whisper-1")
                .addFormDataPart("file", "audio.wav", WavWriter.encode(audioData).toRequestBody("audio/wav".toMediaType()))
                .build()

            Provider.ELEVENLABS_SCRIBE_V2 -> MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model_id", "scribe_v2")
                .addFormDataPart("file_format", "pcm_s16le_16")
                .apply {
                    val languageCode = options.languageCode.trim()
                    if (languageCode.isNotBlank()) addFormDataPart("language_code", languageCode)
                }
                .addFormDataPart("no_verbatim", options.noVerbatim.toString())
                .addFormDataPart("file", "audio.pcm", audioData.toRequestBody("application/octet-stream".toMediaType()))
                .build()
        }

        val builder = Request.Builder()
            .url(
                when (options.provider) {
                    Provider.OPENAI_COMPATIBLE -> transcriptionUrl(options.baseUrl)
                    Provider.ELEVENLABS_SCRIBE_V2 -> ELEVENLABS_TRANSCRIPTION_URL
                }
            )
            .tag(String::class.java, requestId)
            .post(body)

        if (options.apiKey.isNotBlank()) {
            when (options.provider) {
                Provider.OPENAI_COMPATIBLE -> builder.header("Authorization", "Bearer ${options.apiKey}")
                Provider.ELEVENLABS_SCRIBE_V2 -> builder.header("xi-api-key", options.apiKey)
            }
        }

        return builder.build()
    }

    fun transcribe(
        audioData: ByteArray,
        options: Options,
        requestId: String = "unknown",
        callback: (Result) -> Unit
    ) {
        val startedAt = SystemClock.elapsedRealtime()
        log(
            requestId,
            "client_build_start",
            "audioBytes=${audioData.size} provider=${options.provider.prefValue} hasToken=${options.apiKey.isNotBlank()}"
        )

        val request = try {
            buildRequest(audioData, options, requestId)
        } catch (e: IllegalArgumentException) {
            log(requestId, "client_invalid_url", e.message ?: "invalid")
            callback(Result(null, "Invalid transcription URL: ${e.message}"))
            return
        }

        log(requestId, "client_enqueue", "url=${request.url}")

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                log(requestId, "client_failure", "elapsedMs=$elapsedMs error=${e.message}")
                callback(Result(null, e.message, elapsedMs = elapsedMs))
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                    val raw = it.body?.string() ?: ""
                    log(requestId, "client_response_body", "elapsedMs=$elapsedMs status=${it.code} bytes=${raw.length}")
                    val parsed = parseResponse(raw)
                    callback(parsed.copy(statusCode = it.code, elapsedMs = elapsedMs))
                }
            }
        })
    }

    fun transcribe(
        wavData: ByteArray,
        apiKey: String,
        baseUrl: String = "",
        requestId: String = "unknown",
        callback: (Result) -> Unit
    ) {
        transcribe(
            audioData = wavData,
            options = Options(
                provider = Provider.OPENAI_COMPATIBLE,
                apiKey = apiKey,
                baseUrl = baseUrl
            ),
            requestId = requestId,
            callback = callback
        )
    }

    private fun log(requestId: String, stage: String, message: String = "") {
        Log.i(TAG, "trace=$requestId stage=$stage $message")
    }

    private class TimingEventListener(private val requestId: String) : EventListener() {
        private val startedAt = SystemClock.elapsedRealtime()

        override fun dnsStart(call: Call, domainName: String) {
            log("dns_start", "elapsedMs=${elapsed()} host=$domainName")
        }

        override fun connectStart(call: Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy) {
            log("connect_start", "elapsedMs=${elapsed()} address=${inetSocketAddress.hostString}:${inetSocketAddress.port}")
        }

        override fun secureConnectStart(call: Call) {
            log("tls_start", "elapsedMs=${elapsed()}")
        }

        override fun requestHeadersStart(call: Call) {
            log("request_headers_start", "elapsedMs=${elapsed()}")
        }

        override fun requestBodyEnd(call: Call, byteCount: Long) {
            log("request_body_end", "elapsedMs=${elapsed()} bytes=$byteCount")
        }

        override fun responseHeadersStart(call: Call) {
            log("response_headers_start", "elapsedMs=${elapsed()}")
        }

        override fun responseBodyEnd(call: Call, byteCount: Long) {
            log("response_body_end", "elapsedMs=${elapsed()} bytes=$byteCount")
        }

        override fun callFailed(call: Call, ioe: IOException) {
            log("call_failed", "elapsedMs=${elapsed()} error=${ioe.message}")
        }

        private fun elapsed() = SystemClock.elapsedRealtime() - startedAt
        private fun log(stage: String, message: String = "") {
            Log.i(TAG, "trace=$requestId stage=http_$stage $message")
        }
    }
}
