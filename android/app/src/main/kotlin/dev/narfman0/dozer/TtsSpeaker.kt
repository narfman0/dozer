package dev.narfman0.dozer

import android.content.Context
import android.media.AudioAttributes
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale

/**
 * Speaks reply sentences with the phone's text-to-speech engine and reports each one when it has been said.
 * If there is no working engine, sentences are reported as said straight away so the conversation does not stall.
 *
 * Android's TextToSpeech never rebinds after its engine process dies (an engine update, or the system killing
 * it), and every later speak() returns ERROR ("not bound to TTS engine"). So a failed speak() or a failed init
 * rebuilds the TextToSpeech object and replays the sentence, at most once per [REBIND_GAP_MS].
 */
class TtsSpeaker(
    context: Context,
    private val callStream: Boolean,
    private val onSpoken: (reply: Int, index: Int) -> Unit,
) : Speaker {
    private val appContext = context.applicationContext
    private val held = ArrayList<Triple<Int, Int, String>>()
    private var ready = false
    private var failed = false
    private var generation = 0
    private var lastRebind = 0L
    private var tts: TextToSpeech = create()

    private fun create(): TextToSpeech {
        val gen = ++generation
        return TextToSpeech(appContext) { status -> onInit(gen, status) }
    }

    @Synchronized
    private fun onInit(gen: Int, status: Int) {
        if (gen != generation) return // callback from an engine connection we already replaced
        if (status != TextToSpeech.SUCCESS) {
            failed = true
            DozerState.log("! no text-to-speech engine (status $status); replies are shown but not spoken")
            flushHeldAsSpoken()
            return
        }
        tts.setLanguage(Locale.getDefault())
        tts.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(if (callStream) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) {}
            override fun onDone(utteranceId: String) = report(utteranceId)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String) = onError(utteranceId, TextToSpeech.ERROR)
            override fun onError(utteranceId: String, errorCode: Int) {
                // Count it as said so the turn still ends, but say so: the user heard nothing.
                DozerState.log("! text-to-speech failed (code $errorCode)")
                report(utteranceId)
            }
        })
        ready = true
        failed = false
        val pending = held.toList()
        held.clear()
        pending.forEach { enqueue(it.first, it.second, it.third) }
    }

    private fun flushHeldAsSpoken() {
        val pending = held.toList()
        held.clear()
        pending.forEach { onSpoken(it.first, it.second) }
    }

    private fun report(utteranceId: String) {
        val (reply, index) = utteranceId.split(':').map { it.toInt() }
        Log.d("Dozer", "spoken $utteranceId")
        onSpoken(reply, index)
    }

    /** True when a reconnect was started; false when one was tried too recently to try again. */
    private fun rebind(reason: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (lastRebind != 0L && now - lastRebind < REBIND_GAP_MS) return false
        lastRebind = now
        DozerState.log("text-to-speech engine lost ($reason); reconnecting")
        ready = false
        failed = false
        runCatching { tts.shutdown() }
        tts = create()
        return true
    }

    @Synchronized
    override fun speak(reply: Int, index: Int, text: String) {
        when {
            ready -> enqueue(reply, index, text)
            failed -> {
                // The engine was missing at startup or a reconnect failed; try again now and then.
                held += Triple(reply, index, text)
                if (!rebind("retrying after earlier failure")) {
                    held.removeAt(held.size - 1)
                    onSpoken(reply, index)
                }
            }
            else -> held += Triple(reply, index, text)
        }
    }

    @Synchronized
    override fun stop() {
        held.clear()
        if (ready) tts.stop()
    }

    @Synchronized
    fun shutdown() {
        stop()
        generation++ // ignore any init callback still in flight
        tts.shutdown()
    }

    private fun enqueue(reply: Int, index: Int, text: String) {
        if (tts.speak(text, TextToSpeech.QUEUE_ADD, null, "$reply:$index") != TextToSpeech.ERROR) return
        held += Triple(reply, index, text)
        if (!rebind("speak failed")) {
            held.removeAt(held.size - 1)
            DozerState.log("! text-to-speech not bound; reply not spoken")
            onSpoken(reply, index)
        }
    }

    private companion object {
        const val REBIND_GAP_MS = 5_000L
    }
}
