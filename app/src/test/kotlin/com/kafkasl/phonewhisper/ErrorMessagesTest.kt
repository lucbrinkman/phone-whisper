package com.kafkasl.phonewhisper

import org.junit.Assert.assertEquals
import org.junit.Test

class ErrorMessagesTest {
    @Test fun `maps unauthorized transcription errors`() {
        assertEquals(
            "Wrong transcription token",
            ErrorMessages.transcription("Unauthorized", 401)
        )
    }

    @Test fun `maps network failures`() {
        assertEquals(
            "Network error",
            ErrorMessages.transcription("Unable to resolve host whisper.example", null)
        )
    }

    @Test fun `maps server errors`() {
        assertEquals(
            "Transcription server error",
            ErrorMessages.transcription("bad gateway", 502)
        )
    }

    @Test fun `maps empty transcript`() {
        assertEquals(
            "No transcript returned",
            ErrorMessages.transcription("empty transcript", 200)
        )
    }

    @Test fun `empty transcript is not retryable`() {
        assertEquals(
            false,
            TranscriptionFailurePolicy.isRetryable("empty transcript", 200)
        )
    }

    @Test fun `network and server failures are retryable`() {
        assertEquals(
            true,
            TranscriptionFailurePolicy.isRetryable("Unable to resolve host whisper.example", null)
        )
        assertEquals(
            true,
            TranscriptionFailurePolicy.isRetryable("bad gateway", 502)
        )
    }

    @Test fun `rate limit and auth failures are retryable after settings change`() {
        assertEquals(
            true,
            TranscriptionFailurePolicy.isRetryable("rate limit", 429)
        )
        assertEquals(
            true,
            TranscriptionFailurePolicy.isRetryable("Unauthorized", 401)
        )
    }
}
