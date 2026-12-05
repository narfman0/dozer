package dev.narfman0.dozer

/**
 * Cuts a stream of audio frames into speech segments from per-frame speech probabilities.
 *
 * [Event.SpeechStarted] is emitted once speech has lasted [sustainMs], and is always followed later by exactly
 * one [Event.Segment]. Shorter blips produce no events at all.
 */
class Segmenter(
    private val frameMs: Int = Vad.FRAME_MS,
    private val startProb: Float = 0.5f,
    private val endProb: Float = 0.35f,
    private val startFrames: Int = 3,
    sustainMs: Int = 250,
    endSilenceMs: Int = 800,
    preRollMs: Int = 320,
    maxMs: Int = 30_000,
    keepTailMs: Int = 200,
) {
    sealed interface Event {
        data class SpeechStarted(val startedMs: Long) : Event
        class Segment(val pcm: ShortArray, val startedMs: Long) : Event
    }

    private val sustainFrames = sustainMs / frameMs
    private val endSilenceFrames = endSilenceMs / frameMs
    private val preRollFrames = preRollMs / frameMs
    private val maxFrames = maxMs / frameMs
    private val keepTailFrames = keepTailMs / frameMs

    private val preRoll = ArrayDeque<ShortArray>()
    private val frames = ArrayList<ShortArray>()
    private var inSpeech = false
    private var run = 0
    private var speechFrames = 0
    private var silence = 0
    private var announced = false
    private var startedMs = 0L

    /** Feed one frame (the array is kept, so pass a fresh one each time). [nowMs] is the time the frame ended. */
    fun push(frame: ShortArray, prob: Float, nowMs: Long): Event? {
        if (!inSpeech) {
            preRoll.addLast(frame)
            if (preRoll.size > preRollFrames + startFrames) preRoll.removeFirst()
            run = if (prob >= startProb) run + 1 else 0
            if (run < startFrames) return null
            inSpeech = true
            frames.addAll(preRoll)
            preRoll.clear()
            startedMs = nowMs - run.toLong() * frameMs
            speechFrames = run
            run = 0
            silence = 0
            announced = false
            return null
        }
        frames.add(frame)
        if (prob >= endProb) {
            speechFrames++
            silence = 0
        } else {
            silence++
        }
        if (!announced && speechFrames >= sustainFrames) {
            announced = true
            return Event.SpeechStarted(startedMs)
        }
        if (silence < endSilenceFrames && frames.size < maxFrames) return null
        val event = if (announced) Event.Segment(join(frames.size - maxOf(0, silence - keepTailFrames)), startedMs) else null
        frames.clear()
        inSpeech = false
        return event
    }

    private fun join(count: Int): ShortArray {
        val out = ShortArray(frames.take(count).sumOf { it.size })
        var pos = 0
        for (i in 0 until count) {
            System.arraycopy(frames[i], 0, out, pos, frames[i].size)
            pos += frames[i].size
        }
        return out
    }
}
