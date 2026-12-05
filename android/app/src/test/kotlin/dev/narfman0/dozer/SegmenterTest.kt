package dev.narfman0.dozer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmenterTest {
    private val frameMs = Vad.FRAME_MS

    /** Feeds probabilities one frame each; returns the events with the frame number they came out on. */
    private fun run(probs: List<Float>, segmenter: Segmenter = Segmenter()): List<Pair<Int, Segmenter.Event>> =
        probs.mapIndexedNotNull { i, p ->
            segmenter.push(ShortArray(Vad.FRAME) { i.toShort() }, p, (i + 1L) * frameMs)?.let { i to it }
        }

    private fun speech(frames: Int) = List(frames) { 0.9f }
    private fun quiet(frames: Int) = List(frames) { 0.02f }

    @Test fun silenceProducesNothing() {
        assertTrue(run(quiet(300)).isEmpty())
    }

    @Test fun aShortBlipProducesNothing() {
        assertTrue(run(quiet(20) + speech(5) + quiet(60)).isEmpty())
    }

    @Test fun speechIsAnnouncedEarlyThenDeliveredAfterTheSilence() {
        val events = run(quiet(20) + speech(40) + quiet(40))
        assertEquals(2, events.size)
        val (startFrame, started) = events[0]
        val (endFrame, segment) = events[1]
        assertTrue(started is Segmenter.Event.SpeechStarted)
        assertTrue("announced within 400 ms of onset, was frame $startFrame", startFrame - 20 <= 400 / frameMs)
        segment as Segmenter.Event.Segment
        assertEquals("delivered 800 ms after speech ends", 20 + 40 + 800 / frameMs - 1, endFrame)
        assertEquals(20L * frameMs, segment.startedMs)
        // 10 frames of pre-roll, 40 of speech, 6 of kept tail
        assertEquals((10 + 40 + 6) * Vad.FRAME, segment.pcm.size)
        assertEquals("starts with the pre-roll before the onset", 10.toShort(), segment.pcm[0])
    }

    @Test fun aShortPauseDoesNotSplitTheSegment() {
        val events = run(quiet(5) + speech(30) + quiet(15) + speech(30) + quiet(40))
        assertEquals(1, events.count { it.second is Segmenter.Event.Segment })
    }

    @Test fun aLongPauseSplitsIntoTwoSegments() {
        val events = run(quiet(5) + speech(30) + quiet(40) + speech(30) + quiet(40))
        assertEquals(2, events.count { it.second is Segmenter.Event.Segment })
        assertEquals(2, events.count { it.second is Segmenter.Event.SpeechStarted })
    }

    @Test fun wavRoundTripKeepsTheSamples() {
        val pcm = ShortArray(1000) { (it * 31 - 15000).toShort() }
        assertTrue(pcm.contentEquals(Wav.decode(Wav.encode(pcm))))
    }

    @Test fun endlessSpeechIsCutAtTheMaximumLength() {
        val events = run(speech(400), Segmenter(maxMs = 3200))
        val segments = events.map { it.second }.filterIsInstance<Segmenter.Event.Segment>()
        assertTrue(segments.size >= 3)
        assertTrue(segments.all { it.pcm.size <= 100 * Vad.FRAME })
    }
}
