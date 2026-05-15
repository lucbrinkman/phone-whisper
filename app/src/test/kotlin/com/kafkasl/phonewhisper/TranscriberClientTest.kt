package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test

class TranscriberClientTest {

    @Test fun `parses success response`() {
        val r = TranscriberClient.parseResponse("""{"text": "Hello world"}""")
        assertEquals("Hello world", r.text)
        assertNull(r.error)
    }

    @Test fun `parses error response`() {
        val r = TranscriberClient.parseResponse("""{"error":{"message":"Invalid key","type":"auth"}}""")
        assertNull(r.text)
        assertEquals("Invalid key", r.error)
    }

    @Test fun `parses string error response`() {
        val r = TranscriberClient.parseResponse("""{"error":"Unauthorized"}""")
        assertNull(r.text)
        assertEquals("Unauthorized", r.error)
    }

    @Test fun `handles unknown format`() {
        val r = TranscriberClient.parseResponse("""{"foo":"bar"}""")
        assertNull(r.text)
        assertNotNull(r.error)
    }

    @Test fun `handles malformed json`() {
        val r = TranscriberClient.parseResponse("not json")
        assertNull(r.text)
        assertNotNull(r.error)
    }

    @Test fun `uses official OpenAI transcription URL by default`() {
        assertEquals(
            "https://api.openai.com/v1/audio/transcriptions",
            TranscriberClient.transcriptionUrl("")
        )
    }

    @Test fun `builds transcription URL from OpenAI compatible base URL`() {
        assertEquals(
            "http://100.68.233.33:6022/v1/audio/transcriptions",
            TranscriberClient.transcriptionUrl("http://100.68.233.33:6022/v1")
        )
    }

    @Test fun `keeps explicit transcription URL`() {
        assertEquals(
            "http://100.68.233.33:6022/v1/audio/transcriptions",
            TranscriberClient.transcriptionUrl("http://100.68.233.33:6022/v1/audio/transcriptions")
        )
    }

    @Test fun `builds OpenAI compatible request`() {
        val request = TranscriberClient.buildRequest(
            audioData = byteArrayOf(1, 2, 3),
            options = TranscriberClient.Options(
                provider = TranscriberClient.Provider.OPENAI_COMPATIBLE,
                apiKey = "openai-token",
                baseUrl = "http://100.68.233.33:6022/v1"
            ),
            requestId = "test"
        )

        assertEquals("http://100.68.233.33:6022/v1/audio/transcriptions", request.url.toString())
        assertEquals("Bearer openai-token", request.header("Authorization"))
        assertNull(request.header("xi-api-key"))

        val body = request.body as okhttp3.MultipartBody
        assertTrue(body.containsPartNamed("model", "whisper-1"))
        assertTrue(body.containsFilePartNamed("file", "audio.wav"))
    }

    @Test fun `builds ElevenLabs Scribe v2 request with useful options`() {
        val request = TranscriberClient.buildRequest(
            audioData = byteArrayOf(1, 2, 3),
            options = TranscriberClient.Options(
                provider = TranscriberClient.Provider.ELEVENLABS_SCRIBE_V2,
                apiKey = "eleven-token",
                languageCode = "en",
                noVerbatim = true
            ),
            requestId = "test"
        )

        assertEquals("https://api.elevenlabs.io/v1/speech-to-text", request.url.toString())
        assertEquals("eleven-token", request.header("xi-api-key"))
        assertNull(request.header("Authorization"))

        val body = request.body as okhttp3.MultipartBody
        assertTrue(body.containsPartNamed("model_id", "scribe_v2"))
        assertTrue(body.containsPartNamed("file_format", "pcm_s16le_16"))
        assertTrue(body.containsPartNamed("language_code", "en"))
        assertTrue(body.containsPartNamed("no_verbatim", "true"))
        assertTrue(body.containsFilePartNamed("file", "audio.pcm"))
    }

    @Test fun `omits blank ElevenLabs language code`() {
        val request = TranscriberClient.buildRequest(
            audioData = byteArrayOf(1, 2, 3),
            options = TranscriberClient.Options(
                provider = TranscriberClient.Provider.ELEVENLABS_SCRIBE_V2,
                apiKey = "eleven-token",
                languageCode = "  ",
                noVerbatim = false
            ),
            requestId = "test"
        )

        val body = request.body as okhttp3.MultipartBody
        assertFalse(body.hasPartNamed("language_code"))
        assertTrue(body.containsPartNamed("no_verbatim", "false"))
    }

    private fun okhttp3.MultipartBody.hasPartNamed(name: String): Boolean =
        (0 until size).any { index ->
            val part = part(index)
            part.headers?.get("Content-Disposition")?.contains("name=\"$name\"") == true
        }

    private fun okhttp3.MultipartBody.containsPartNamed(name: String, value: String): Boolean =
        (0 until size).any { index ->
            val part = part(index)
            part.headers?.get("Content-Disposition")?.contains("name=\"$name\"") == true &&
                part.body.contentType() == null &&
                part.body.bodyToString() == value
        }

    private fun okhttp3.MultipartBody.containsFilePartNamed(name: String, filename: String): Boolean =
        (0 until size).any { index ->
            val part = part(index)
            val disposition = part.headers?.get("Content-Disposition").orEmpty()
            disposition.contains("name=\"$name\"") && disposition.contains("filename=\"$filename\"")
        }

    private fun okhttp3.RequestBody.bodyToString(): String {
        val buffer = okio.Buffer()
        writeTo(buffer)
        return buffer.readUtf8()
    }
}
