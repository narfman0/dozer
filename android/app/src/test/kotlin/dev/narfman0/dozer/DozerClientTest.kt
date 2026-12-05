package dev.narfman0.dozer

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

class DozerClientTest {
    private lateinit var server: MockWebServer
    private val meta = SegmentMeta(id = "seg-1", device = "test", startedMs = 1234, speaking = true, heard = "One.")
    private val reply = """{"type":"transcript","text":"Dozer, hi","noise":false,"addressed":true,"duplicate":false,"kind":"speech"}
{"type":"sentence","index":0,"text":"Hello."}
{"type":"done"}
"""

    @Before fun up() { server = MockWebServer().also { it.start() } }
    @After fun down() { server.shutdown() }

    private fun client(key: String = "k") = DozerClient({ ServerConfig(server.url("/").toString(), key) })

    private fun events(client: DozerClient = client()): List<ServerEvent> {
        val out = ArrayList<ServerEvent>()
        client.stream(client.segmentCall(meta, byteArrayOf(1, 2, 3))) { out += it }
        return out
    }

    @Test fun sendsKeyMetaAndAudioAndParsesTheEventStream() {
        server.enqueue(MockResponse().setBody(reply))
        assertEquals(
            listOf(ServerEvent.Transcript("Dozer, hi", noise = false, addressed = true, duplicate = false, kind = "speech"),
                ServerEvent.Sentence(0, "Hello."), ServerEvent.Done),
            events())
        val request = server.takeRequest()
        assertEquals("/v1/segments", request.path)
        assertEquals("Bearer k", request.getHeader("Authorization"))
        val body = request.body.readUtf8()
        assertTrue(body, body.contains(""""id":"seg-1""""))
        assertTrue(body, body.contains(""""started_ms":1234"""))
        assertTrue(body, body.contains(""""speaking":true"""))
        assertTrue(body, body.contains(""""heard":"One.""""))
        assertTrue(body, body.contains("name=\"audio\"; filename=\"segment.wav\""))
    }

    @Test fun anUnaddressedTranscriptIsACompleteAnswer() {
        server.enqueue(MockResponse().setBody("""{"type":"transcript","text":"hay","noise":false,"addressed":false,"duplicate":false}""" + "\n"))
        assertEquals(1, events().size)
    }

    @Test fun aReplyThatStopsBeforeDoneIsAnError() {
        server.enqueue(MockResponse().setBody(reply.substringBefore("""{"type":"done"}""")))
        try {
            events()
            fail("expected IOException")
        } catch (e: IOException) {
            assertEquals("reply stream ended early", e.message)
        }
    }

    @Test fun serverErrorsAreRetryableAndBadKeysAreNot() {
        server.enqueue(MockResponse().setResponseCode(502))
        server.enqueue(MockResponse().setResponseCode(401))
        val codes = (1..2).map {
            try {
                events()
                error("expected HttpStatusException")
            } catch (e: HttpStatusException) {
                e.code to e.retryable
            }
        }
        assertEquals(listOf(502 to true, 401 to false), codes)
    }

    @Test fun statusSummarisesBackendsAndNamesAWrongKey() {
        server.enqueue(MockResponse().setBody("""{"ok":false,"stt":true,"hermes":false}"""))
        assertEquals("speech-to-text ok, Hermes DOWN", client().status())
        server.enqueue(MockResponse().setResponseCode(401))
        try {
            client().status()
            fail("expected IOException")
        } catch (e: IOException) {
            assertEquals("wrong key", e.message)
        }
    }

    @Test fun acceptsAnAddressWithoutAScheme() {
        assertEquals("http://myhost:8650", DozerClient.normalize(" myhost:8650/ "))
        assertEquals("https://x.example", DozerClient.normalize("https://x.example"))
    }

    // RetryingUploader, run inline so the test is deterministic.
    private fun upload(): List<UploadEvent> {
        val out = CopyOnWriteArrayList<UploadEvent>()
        RetryingUploader(client(), Executor { it.run() }, sleep = {}).upload(meta, byteArrayOf(1)) { out += it }
        return out
    }

    @Test fun uploaderRetriesTheSameSegmentUntilTheServerAnswers() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        server.enqueue(MockResponse().setResponseCode(502))
        server.enqueue(MockResponse().setBody(reply))
        val out = upload()
        assertEquals(3, out.size)
        assertTrue(out.all { it is UploadEvent.Server })
        assertEquals(3, server.requestCount)
        server.takeRequest()
        assertTrue(server.takeRequest().body.readUtf8().contains(""""id":"seg-1""""))
        assertTrue(server.takeRequest().body.readUtf8().contains(""""id":"seg-1""""))
    }

    @Test fun uploaderDoesNotRetryAWrongKeyOrABrokenReply() {
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(listOf<UploadEvent>(UploadEvent.Failed("server returned HTTP 401")), upload())
        server.enqueue(MockResponse().setBody(reply.substringBefore("""{"type":"done"}""")))
        val out = upload()
        assertEquals(UploadEvent.Failed("reply stream ended early"), out.last())
        assertFalse(out.dropLast(1).any { it is UploadEvent.Failed })
        assertEquals(2, server.requestCount)
    }

    @Test fun uploaderGivesUpAfterItsRetries() {
        repeat(5) { server.enqueue(MockResponse().setResponseCode(503)) }
        assertEquals(listOf<UploadEvent>(UploadEvent.Failed("server returned HTTP 503")), upload())
        assertEquals(5, server.requestCount)
    }
}
