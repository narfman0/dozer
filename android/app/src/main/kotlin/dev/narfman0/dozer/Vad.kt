package dev.narfman0.dozer

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import java.nio.LongBuffer

/** Speech probability (0..1) for one frame of [FRAME] samples at 16 kHz. Frames must be fed in order. */
fun interface Vad {
    fun probability(frame: ShortArray): Float

    companion object {
        const val SAMPLE_RATE = 16000
        const val FRAME = 512
        const val FRAME_MS = FRAME * 1000 / SAMPLE_RATE
    }
}

/** Silero VAD v5 (MIT). The model wants each frame prefixed with the last 64 samples of the one before. */
class SileroVad(model: ByteArray) : Vad, AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession = env.createSession(model, OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(1)
        setInterOpNumThreads(1)
    })
    private val input = FloatArray(CONTEXT + Vad.FRAME)
    private var state = FloatArray(2 * 128)
    private val rate = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(Vad.SAMPLE_RATE.toLong())), longArrayOf())

    override fun probability(frame: ShortArray): Float {
        require(frame.size == Vad.FRAME) { "frame must be ${Vad.FRAME} samples" }
        System.arraycopy(input, Vad.FRAME, input, 0, CONTEXT)
        for (i in frame.indices) input[CONTEXT + i] = frame[i] / 32768f
        OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, input.size.toLong())).use { audio ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(state), longArrayOf(2, 1, 128)).use { st ->
                session.run(mapOf("input" to audio, "state" to st, "sr" to rate)).use { out ->
                    val prob = (out[0].value as Array<*>)[0] as FloatArray
                    val next = out[1].value as Array<*>
                    for (layer in 0 until 2) {
                        val row = (next[layer] as Array<*>)[0] as FloatArray
                        System.arraycopy(row, 0, state, layer * 128, 128)
                    }
                    return prob[0]
                }
            }
        }
    }

    override fun close() {
        rate.close()
        session.close()
    }

    private companion object {
        const val CONTEXT = 64
    }
}
