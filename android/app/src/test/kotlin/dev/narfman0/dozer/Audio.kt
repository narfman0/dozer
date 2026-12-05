package dev.narfman0.dozer

import java.io.File

/** Test helpers for real audio: the server's fixture clips and the bundled Silero model. */
object Audio {
    val model: ByteArray get() = File("src/main/assets/silero_vad.onnx").readBytes()

    /** Samples of a 16 kHz mono 16-bit WAV from server/tests/fixtures. */
    fun fixture(name: String): ShortArray = Wav.decode(File("../../server/tests/fixtures/$name").readBytes())

    fun silence(ms: Int) = ShortArray(Vad.SAMPLE_RATE / 1000 * ms)

    /** Runs audio through the real model and segmenter as the service does; returns the events in order. */
    fun segment(pcm: ShortArray, segmenter: Segmenter = Segmenter()): List<Segmenter.Event> {
        val events = ArrayList<Segmenter.Event>()
        SileroVad(model).use { vad ->
            var i = 0
            while (i + Vad.FRAME <= pcm.size) {
                val frame = pcm.copyOfRange(i, i + Vad.FRAME)
                i += Vad.FRAME
                segmenter.push(frame, vad.probability(frame), i * 1000L / Vad.SAMPLE_RATE)?.let(events::add)
            }
        }
        return events
    }
}
