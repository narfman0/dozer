package dev.narfman0.dozer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnControllerTest {
    private class FakeSpeaker : Speaker {
        val log = ArrayList<String>()
        override fun speak(reply: Int, index: Int, text: String) { log += "say $reply:$index $text" }
        override fun stop() { log += "stop" }
        fun said() = log.filter { it.startsWith("say") }
    }

    private class Sent(val meta: SegmentMeta, val onEvent: (UploadEvent) -> Unit) {
        var cancelled = false
        fun server(e: ServerEvent) = onEvent(UploadEvent.Server(e))
        fun transcript(text: String, addressed: Boolean, noise: Boolean = false) =
            server(ServerEvent.Transcript(text, noise, addressed, duplicate = false))
        fun sentence(i: Int, text: String) = server(ServerEvent.Sentence(i, text))
    }

    private val speaker = FakeSpeaker()
    private val sent = ArrayList<Sent>()
    private var clock = 100_000L
    private var bargeIn = true
    private val replying = ArrayList<Boolean>()
    private val controller = TurnController(
        onReplying = { replying += it },
        speaker = speaker,
        uploader = { meta, _, onEvent -> Sent(meta, onEvent).also { sent += it }.let { s -> { s.cancelled = true } } },
        device = "test", bargeIn = { bargeIn }, now = { clock },
    )

    private fun say(startedMs: Long = clock): Sent {
        controller.onSpeechStarted()
        controller.onSegment(ShortArray(16000), startedMs)
        return sent.last()
    }

    /** A reply of two sentences, with the first one fully spoken and the second in progress. */
    private fun midReply(): Sent {
        val first = say()
        first.transcript("Dozer, count", addressed = true)
        first.sentence(0, "One.")
        first.sentence(1, "Two.")
        first.server(ServerEvent.Done)
        controller.onSpoken(1, 0)
        speaker.log.clear()
        return first
    }

    @Test fun ambientSpeechIsUploadedAndNothingIsSpoken() {
        val s = say()
        assertFalse(s.meta.speaking)
        assertEquals(null, s.meta.sinceReplyMs)
        s.transcript("move the hay", addressed = false)
        assertTrue(speaker.said().isEmpty())
        assertFalse(controller.busy)
    }

    @Test fun aReplyIsSpokenInOrderAndTheNextSegmentCarriesTheTimeSinceItEnded() {
        val s = say()
        s.transcript("Dozer, count", addressed = true)
        s.sentence(0, "One.")
        s.sentence(1, "Two.")
        s.server(ServerEvent.Done)
        assertEquals(listOf("say 1:0 One.", "say 1:1 Two."), speaker.said())
        controller.onSpoken(1, 0)
        assertTrue("still speaking the second sentence", controller.busy)
        clock = 105_000
        controller.onSpoken(1, 1)
        assertFalse(controller.busy)
        val next = say(startedMs = 107_500)
        assertEquals(2500L, next.meta.sinceReplyMs)
        assertFalse(next.meta.speaking)
    }

    @Test fun talkingOverAReplyStopsItAtOnceAndReportsWhatWasHeard() {
        val first = midReply()
        controller.onSpeechStarted()
        assertEquals("playback stops as soon as speech is sustained", listOf("stop"), speaker.log)
        controller.onSegment(ShortArray(16000), clock)
        val barge = sent.last()
        assertTrue(barge.meta.speaking)
        assertEquals("One.", barge.meta.heard)
        assertEquals(null, barge.meta.sinceReplyMs)

        barge.transcript("no, Spain", addressed = true)
        assertTrue("the old reply's stream is abandoned", first.cancelled)
        barge.sentence(0, "Madrid.")
        assertEquals(listOf("say 2:0 Madrid."), speaker.said())
        assertEquals("one stretch of replying across both replies", listOf(true), replying)
        barge.server(ServerEvent.Done)
        controller.onSpoken(2, 0)
        assertEquals(listOf(true, false), replying)
        first.sentence(2, "Three.")
        assertEquals("late sentences of the old reply are dropped", listOf("say 2:0 Madrid."), speaker.said())
    }

    @Test fun noiseOverAReplyResumesFromTheInterruptedSentence() {
        midReply()
        val cough = say()
        assertEquals(listOf("stop"), speaker.log)
        cough.transcript("", addressed = false, noise = true)
        assertEquals(listOf("say 1:1 Two."), speaker.said())
        controller.onSpoken(1, 1)
        assertFalse(controller.busy)
    }

    @Test fun aFailedUploadOverAReplyAlsoResumesIt() {
        midReply()
        val lost = say()
        lost.onEvent(UploadEvent.Failed("network error"))
        assertEquals(listOf("say 1:1 Two."), speaker.said())
    }

    @Test fun playbackWaitsWhileTheUserIsStillTalking() {
        midReply()
        val a = say()
        controller.onSpeechStarted()                 // talking again before the first verdict is back
        a.transcript("", addressed = false, noise = true)
        assertTrue("no resume mid-speech", speaker.said().isEmpty())
        controller.onSegment(ShortArray(16000), clock)
        sent.last().transcript("", addressed = false, noise = true)
        assertEquals(listOf("say 1:1 Two."), speaker.said())
    }

    @Test fun afterTwoFalseAlarmsTheReplyKeepsPlayingUntilTheServerConfirmsSpeech() {
        midReply()
        repeat(2) { say().transcript("", addressed = false, noise = true) }
        speaker.log.clear()
        controller.onSpeechStarted()
        assertTrue("no third instant stop", speaker.log.isEmpty())
        controller.onSegment(ShortArray(16000), clock)
        sent.last().transcript("stop", addressed = true)
        assertEquals(listOf("stop"), speaker.log)
    }

    @Test fun withBargeInOffTheMicrophoneIsIgnoredDuringAReply() {
        bargeIn = false
        midReply()
        val before = sent.size
        controller.onSpeechStarted()
        controller.onSegment(ShortArray(16000), clock)
        assertTrue(speaker.log.isEmpty())
        assertEquals(before, sent.size)
    }

    @Test fun aServerErrorEndsTheTurnSoListeningContinues() {
        val s = say()
        s.transcript("Dozer, hi", addressed = true)
        s.server(ServerEvent.Error("Hermes unreachable"))
        assertFalse(controller.busy)
    }

    @Test fun aNewReplyStaysQuietUntilTheUserStopsTalking() {
        val first = say()
        controller.onSpeechStarted()                 // the user carries on after a short pause
        first.transcript("Dozer, remind me", addressed = true)
        first.sentence(0, "Sure.")
        assertTrue(speaker.said().isEmpty())
        controller.onSegment(ShortArray(16000), clock)
        assertTrue(sent.last().meta.speaking)
        assertEquals("", sent.last().meta.heard)
    }
}
