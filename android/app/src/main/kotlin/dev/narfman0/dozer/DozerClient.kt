package dev.narfman0.dozer

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

data class ServerConfig(val url: String, val key: String)

@Serializable
data class SegmentMeta(
    val id: String,
    val device: String,
    @SerialName("started_ms") val startedMs: Long,
    val speaking: Boolean = false,
    val heard: String = "",
    @SerialName("since_reply_ms") val sinceReplyMs: Long? = null,
)

sealed interface ServerEvent {
    data class Transcript(
        val text: String, val noise: Boolean, val addressed: Boolean, val duplicate: Boolean, val kind: String = "",
    ) : ServerEvent
    data class Sentence(val index: Int, val text: String) : ServerEvent
    data object Done : ServerEvent
    data object Cancelled : ServerEvent
    data class Error(val message: String) : ServerEvent
}

/** The server answered, but not with 200. [retryable] is false when asking again cannot help (bad key, bad request). */
class HttpStatusException(val code: Int) : IOException("server returned HTTP $code") {
    val retryable get() = code >= 500
}

/** Talks to dozer-server. All calls block; run them off the main thread. */
class DozerClient(private val config: () -> ServerConfig, base: OkHttpClient = OkHttpClient()) {
    // A reply can sit silent while Hermes runs tools, so the read timeout is long.
    private val http = base.newBuilder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(180, TimeUnit.SECONDS).build()
    private val json = Json { ignoreUnknownKeys = true }

    private fun request(path: String): Request.Builder {
        val c = config()
        return Request.Builder().url(normalize(c.url) + path).header("Authorization", "Bearer ${c.key}")
    }

    /** One line describing the server's health, or an exception saying what is wrong. */
    fun status(): String = http.newCall(request("/v1/status").build()).execute().use { resp ->
        if (resp.code == 401) throw IOException("wrong key")
        if (!resp.isSuccessful) throw HttpStatusException(resp.code)
        val o = json.parseToJsonElement(resp.body.string()).jsonObject
        val stt = o["stt"]?.jsonPrimitive?.boolean == true
        val hermes = o["hermes"]?.jsonPrimitive?.boolean == true
        "speech-to-text ${if (stt) "ok" else "DOWN"}, Hermes ${if (hermes) "ok" else "DOWN"}"
    }

    fun segmentCall(meta: SegmentMeta, wav: ByteArray): Call {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("meta", json.encodeToString(SegmentMeta.serializer(), meta))
            .addFormDataPart("audio", "segment.wav", wav.toRequestBody("audio/wav".toMediaType()))
            .build()
        return http.newCall(request("/v1/segments").post(body).build())
    }

    /**
     * Runs [call] and reports each event as it arrives. Returns when the stream ends properly; throws
     * IOException when the connection fails or the stream stops before the reply is complete.
     */
    fun stream(call: Call, onEvent: (ServerEvent) -> Unit) {
        call.execute().use { resp ->
            if (!resp.isSuccessful) throw HttpStatusException(resp.code)
            val source = resp.body.source()
            var awaitingEnd = false
            while (true) {
                val line = source.readUtf8Line() ?: break
                if (line.isBlank()) continue
                val event = parse(line) ?: continue
                awaitingEnd = when (event) {
                    is ServerEvent.Transcript -> event.addressed
                    is ServerEvent.Sentence -> true
                    else -> false
                }
                onEvent(event)
            }
            if (awaitingEnd) throw IOException("reply stream ended early")
        }
    }

    private fun parse(line: String): ServerEvent? {
        val o = json.parseToJsonElement(line).jsonObject
        fun str(k: String) = o[k]?.jsonPrimitive?.content ?: ""
        fun flag(k: String) = o[k]?.jsonPrimitive?.boolean == true
        return when (str("type")) {
            "transcript" -> ServerEvent.Transcript(str("text"), flag("noise"), flag("addressed"), flag("duplicate"), str("kind"))
            "sentence" -> ServerEvent.Sentence(o["index"]?.jsonPrimitive?.int ?: 0, str("text"))
            "done" -> ServerEvent.Done
            "cancelled" -> ServerEvent.Cancelled
            "error" -> ServerEvent.Error(str("message"))
            else -> null
        }
    }

    companion object {
        /** `host:8650` is accepted and gets `http://`. */
        fun normalize(url: String): String {
            val u = url.trim().trimEnd('/')
            return if (u.startsWith("http://") || u.startsWith("https://")) u else "http://$u"
        }
    }
}
