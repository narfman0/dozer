package dev.narfman0.dozer

import java.util.UUID

interface Speaker {
    /** Queue one sentence. [onSpoken] must be reported with the same [reply] and [index] when it has been said in full. */
    fun speak(reply: Int, index: Int, text: String)
    /** Stop at once and forget everything queued. */
    fun stop()
}

sealed interface UiEvent {
    data class Heard(val text: String, val addressed: Boolean) : UiEvent
    data class Said(val text: String) : UiEvent
    /** Heard, but dropped by the server as noise or as the phone's own voice. For diagnosis only. */
    data class Ignored(val text: String, val kind: String) : UiEvent
    data class Problem(val message: String) : UiEvent
}

/**
 * The phone's turn-taking: uploads each speech segment, speaks the reply, and handles the user talking over it.
 *
 * While a reply is being generated or spoken, sustained speech stops playback at once. The server then decides:
 * noise means playback resumes from the interrupted sentence, real speech means the old reply is dropped and the
 * new one follows. With [bargeIn] off, the microphone is ignored while a reply is in progress.
 */
class TurnController(
    private val speaker: Speaker,
    private val uploader: Uploader,
    private val device: String,
    private val bargeIn: () -> Boolean = { true },
    private val now: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val ui: (UiEvent) -> Unit = {},
    /** Told true when a reply starts being produced and false when the last one has ended. */
    private val onReplying: (Boolean) -> Unit = {},
) {
    private class Reply(val number: Int) {
        val sentences = ArrayList<String>()
        var spoken = 0
        var finished = false
        var falseAlarms = 0
        var cancel: () -> Unit = {}
    }

    private class Upload(val reply: Reply, val overReply: Boolean) {
        var judged = false
    }

    private var reply: Reply? = null
        set(value) {
            val was = field != null
            field = value
            if (was != (value != null)) onReplying(value != null)
        }
    private var replies = 0
    private var paused = false
    private var userSpeaking = false
    private var pendingVerdicts = 0
    private var lastReplyEndMs: Long? = null

    val busy: Boolean @Synchronized get() = reply != null

    @Synchronized
    fun onSpeechStarted() {
        userSpeaking = true
        val r = reply ?: return
        // After two pauses that turned out to be noise or echo, keep talking and let the server's verdict decide.
        if (!bargeIn() || paused || r.falseAlarms >= MAX_FALSE_ALARMS) return
        paused = true
        speaker.stop()
    }

    @Synchronized
    fun onSegment(pcm: ShortArray, startedMs: Long) {
        userSpeaking = false
        val current = reply
        if (current != null && !bargeIn()) return
        val meta = SegmentMeta(
            id = newId(), device = device, startedMs = startedMs,
            speaking = current != null,
            heard = current?.let { it.sentences.take(it.spoken).joinToString(" ") } ?: "",
            sinceReplyMs = if (current == null) lastReplyEndMs?.let { maxOf(0, startedMs - it) } else null,
        )
        val upload = Upload(Reply(++replies), overReply = current != null)
        if (upload.overReply) pendingVerdicts++
        upload.reply.cancel = uploader.upload(meta, Wav.encode(pcm)) { onUpload(upload, it) }
    }

    @Synchronized
    fun onSpoken(replyNumber: Int, index: Int) {
        val r = reply ?: return
        if (r.number != replyNumber || paused) return
        r.spoken = maxOf(r.spoken, index + 1)
        endIfComplete(r)
    }

    /** Stop talking and drop everything in flight (the service is stopping or pausing). */
    @Synchronized
    fun reset() {
        reply?.cancel?.invoke()
        reply = null
        paused = false
        userSpeaking = false
        pendingVerdicts = 0
        speaker.stop()
    }

    @Synchronized
    private fun onUpload(upload: Upload, event: UploadEvent) {
        val mine = upload.reply
        when (event) {
            is UploadEvent.Server -> when (val e = event.event) {
                is ServerEvent.Transcript -> {
                    judge(upload)
                    if (!e.noise && !e.duplicate) ui(UiEvent.Heard(e.text, e.addressed))
                    else if (e.noise && e.text.isNotBlank()) ui(UiEvent.Ignored(e.text, e.kind))
                    if (e.addressed) {
                        reply?.takeIf { it !== mine }?.cancel?.invoke()
                        speaker.stop()
                        reply = mine
                        paused = userSpeaking
                    } else {
                        resumeIfClear()
                    }
                }
                is ServerEvent.Sentence -> if (reply === mine) {
                    mine.sentences.add(e.text)
                    ui(UiEvent.Said(e.text))
                    if (!paused) speaker.speak(mine.number, mine.sentences.size - 1, e.text)
                }
                is ServerEvent.Done, is ServerEvent.Cancelled -> finish(mine)
                is ServerEvent.Error -> {
                    ui(UiEvent.Problem(e.message))
                    finish(mine)
                }
            }
            is UploadEvent.Failed -> {
                ui(UiEvent.Problem(event.message))
                if (!upload.judged) {
                    judge(upload)
                    resumeIfClear()
                }
                finish(mine)
            }
        }
    }

    private fun judge(upload: Upload) {
        if (upload.judged) return
        upload.judged = true
        if (upload.overReply) pendingVerdicts--
    }

    /** Pick playback back up from the interrupted sentence, unless the user is still talking or a verdict is due. */
    private fun resumeIfClear() {
        val r = reply ?: return
        if (!paused || userSpeaking || pendingVerdicts > 0) return
        paused = false
        r.falseAlarms++
        for (i in r.spoken until r.sentences.size) speaker.speak(r.number, i, r.sentences[i])
        endIfComplete(r)
    }

    private fun finish(r: Reply) {
        r.finished = true
        endIfComplete(r)
    }

    private fun endIfComplete(r: Reply) {
        if (reply !== r || paused || !r.finished || r.spoken < r.sentences.size) return
        reply = null
        lastReplyEndMs = now()
    }

    private companion object {
        const val MAX_FALSE_ALARMS = 2
    }
}
