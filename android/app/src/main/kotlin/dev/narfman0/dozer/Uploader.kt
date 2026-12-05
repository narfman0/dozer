package dev.narfman0.dozer

import okhttp3.Call
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

sealed interface UploadEvent {
    data class Server(val event: ServerEvent) : UploadEvent
    /** The upload was given up on, or its reply stream broke. Nothing more will arrive. */
    data class Failed(val message: String) : UploadEvent
}

fun interface Uploader {
    /** Sends one segment and reports what comes back. Returns a function that abandons it. */
    fun upload(meta: SegmentMeta, wav: ByteArray, onEvent: (UploadEvent) -> Unit): () -> Unit
}

/**
 * Uploads on [executor], retrying with the same segment id while the server has not answered at all.
 * The server ignores an id it has already handled, so a retry never logs or answers twice.
 */
class RetryingUploader(
    private val client: DozerClient,
    private val executor: Executor,
    private val backoffMs: List<Long> = listOf(1_000, 3_000, 10_000, 30_000),
    private val sleep: (Long) -> Unit = Thread::sleep,
) : Uploader {
    override fun upload(meta: SegmentMeta, wav: ByteArray, onEvent: (UploadEvent) -> Unit): () -> Unit {
        val cancelled = AtomicBoolean(false)
        val current = AtomicReference<Call?>()
        executor.execute {
            var attempt = 0
            while (!cancelled.get()) {
                var answered = false
                try {
                    val call = client.segmentCall(meta, wav)
                    current.set(call)
                    if (cancelled.get()) return@execute
                    client.stream(call) {
                        answered = true
                        onEvent(UploadEvent.Server(it))
                    }
                    return@execute
                } catch (e: IOException) {
                    if (cancelled.get()) return@execute
                    val retry = !answered && attempt < backoffMs.size && (e !is HttpStatusException || e.retryable)
                    if (!retry) {
                        onEvent(UploadEvent.Failed(e.message ?: "network error"))
                        return@execute
                    }
                    sleep(backoffMs[attempt++])
                }
            }
        }
        return {
            cancelled.set(true)
            current.get()?.cancel()
        }
    }
}
