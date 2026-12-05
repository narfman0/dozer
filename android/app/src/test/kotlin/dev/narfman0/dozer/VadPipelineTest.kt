package dev.narfman0.dozer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The bundled Silero model and the segmenter on real speech clips, as the service runs them. */
class VadPipelineTest {
    private fun segments(events: List<Segmenter.Event>) = events.filterIsInstance<Segmenter.Event.Segment>()

    @Test fun silenceProducesNoSegments() {
        assertTrue(Audio.segment(Audio.silence(5000)).isEmpty())
    }

    @Test fun oneSpokenSentenceBecomesOneSegmentCoveringIt() {
        val clip = Audio.fixture("capital-am_michael.wav")
        val events = Audio.segment(Audio.silence(1000) + clip + Audio.silence(1500))
        assertEquals(2, events.size)
        assertTrue(events[0] is Segmenter.Event.SpeechStarted)
        val segment = segments(events).single()
        val clipMs = clip.size * 1000L / Vad.SAMPLE_RATE
        val segmentMs = segment.pcm.size * 1000L / Vad.SAMPLE_RATE
        assertTrue("segment $segmentMs ms should cover the $clipMs ms clip", segmentMs in (clipMs - 400)..(clipMs + 700))
        assertTrue("starts near 1000 ms, was ${segment.startedMs}", segment.startedMs in 900..1500)
    }

    @Test fun twoSentencesWithAPauseBecomeTwoSegments() {
        val audio = Audio.silence(500) + Audio.fixture("capital-af_heart.wav") + Audio.silence(2000) +
            Audio.fixture("ambient-bm_george.wav") + Audio.silence(1500)
        assertEquals(2, segments(Audio.segment(audio)).size)
    }
}
