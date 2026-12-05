package dev.narfman0.dozer

import java.nio.ByteBuffer
import java.nio.ByteOrder

object Wav {
    /** 16-bit mono PCM wrapped in a WAV header. */
    fun encode(pcm: ShortArray, sampleRate: Int = 16000): ByteArray {
        val dataLen = pcm.size * 2
        val buf = ByteBuffer.allocate(44 + dataLen).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray()).putInt(36 + dataLen).put("WAVE".toByteArray())
        buf.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
        buf.putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
        buf.put("data".toByteArray()).putInt(dataLen)
        for (s in pcm) buf.putShort(s)
        return buf.array()
    }

    /** Samples of a 16-bit mono WAV, whatever other chunks it carries. */
    fun decode(bytes: ByteArray): ShortArray {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val size = buf.getInt(pos + 4)
            if (String(bytes, pos, 4) == "data") {
                val count = minOf(size, bytes.size - pos - 8) / 2
                return ShortArray(count) { buf.getShort(pos + 8 + it * 2) }
            }
            pos += 8 + size + (size and 1)
        }
        throw IllegalArgumentException("not a WAV file with a data chunk")
    }
}
