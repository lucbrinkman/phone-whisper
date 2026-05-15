package com.kafkasl.phonewhisper

object ErrorMessages {
    fun transcription(error: String?, statusCode: Int?): String {
        val raw = error.orEmpty()
        val lower = raw.lowercase()

        return when {
            statusCode == 401 || lower.contains("unauthorized") || lower.contains("incorrect api key") ->
                "Wrong transcription token"
            statusCode == 429 || lower.contains("rate limit") ->
                "Transcription rate limited"
            statusCode != null && statusCode >= 500 ->
                "Transcription server error"
            lower.contains("failed to connect") ||
                lower.contains("timeout") ||
                lower.contains("timed out") ||
                lower.contains("unable to resolve host") ||
                lower.contains("network") ->
                "Network error"
            raw.isBlank() || lower.contains("empty transcript") ->
                "No transcript returned"
            else -> raw.take(120)
        }
    }

    fun local(error: String?): String =
        "Local transcription failed: ${error.orEmpty().ifBlank { "unknown error" }.take(80)}"
}

object TranscriptionFailurePolicy {
    fun isRetryable(error: String?, statusCode: Int?): Boolean {
        val raw = error.orEmpty()
        val lower = raw.lowercase()
        return when {
            raw.isBlank() || lower.contains("empty transcript") -> false
            statusCode == 401 || lower.contains("unauthorized") || lower.contains("incorrect api key") -> true
            statusCode == 429 || lower.contains("rate limit") -> true
            statusCode != null && statusCode >= 500 -> true
            lower.contains("failed to connect") ||
                lower.contains("timeout") ||
                lower.contains("timed out") ||
                lower.contains("unable to resolve host") ||
                lower.contains("network") -> true
            else -> false
        }
    }
}
