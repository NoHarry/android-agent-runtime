package cc.noharry.agent.models

import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.reliability.RuntimeErrorCode

/**
 * CR and LF never occur inside a UTF-8 code point. Buffer bytes until a line is complete, so even
 * single-byte network chunks need no lossy decoding or reassembly of partial Unicode characters.
 */
internal class SseDecoder(private val provider: String) {
    private var line = ByteArray(1024)
    private var length = 0
    private var eventBytes = 0
    private var skipLf = false
    private var firstLine = true
    private var rawJson = false
    private var hasData = false
    private val data = StringBuilder()

    suspend fun feed(bytes: ByteArray, emit: suspend (String) -> Unit) {
        for (byte in bytes) {
            val lf = byte == 10.toByte()
            val cr = byte == 13.toByte()
            val skip = lf && skipLf
            skipLf = cr
            if (skip) continue
            if (++eventBytes > MAX_EVENT_BYTES) malformed("SSE event exceeds 4 MiB")
            if (lf || cr) {
                endLine(emit)
            } else {
                if (length == line.size) line = line.copyOf(line.size * 2)
                line[length++] = byte
            }
        }
    }

    suspend fun finish(emit: suspend (String) -> Unit) {
        if (length > 0) endLine(emit)
        if (hasData) dispatch(emit)
    }

    private suspend fun endLine(emit: suspend (String) -> Unit) {
        val text = try {
            line.decodeToString(0, length, throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            malformed("Invalid UTF-8 in SSE response")
        }
        length = 0
        val field = if (firstLine) text.removePrefix("\uFEFF") else text
        firstLine = false
        // Google may return a JSON error envelope instead of SSE even for streamGenerateContent.
        if (!hasData && field.trimStart().startsWith('{')) rawJson = true
        when {
            rawJson -> append(field)
            field.isEmpty() -> dispatch(emit)
            field == "data" -> append("")
            field.startsWith("data:") -> append(field.substring(5).removePrefix(" "))
        }
    }

    private fun append(value: String) {
        if (hasData) data.append('\n')
        data.append(value)
        hasData = true
    }

    private suspend fun dispatch(emit: suspend (String) -> Unit) {
        if (hasData) emit(data.toString())
        hasData = false
        eventBytes = 0
        data.clear()
    }

    private fun malformed(detail: String): Nothing =
        throw ModelClientException(RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED, false, "$provider: $detail.")

    private companion object {
        const val MAX_EVENT_BYTES = 4 * 1024 * 1024
    }
}
