package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.runtime.log.sha256Hex
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest

/**
 * A request in canonical form (`docs/design/log-as-source-detail.md` 2.1): every field of a `ModelRequest`, its
 * messages as `message` records write `m` with every value inline, its images named by the hash of their bytes.
 */
internal data class CanonicalRequest(
    val system: String? = null,
    val model: ModelRef? = null,
    val cacheKey: String? = null,
    val toolChoice: String? = null,
    val tools: List<LoggedTool> = emptyList(),
    val messages: List<LoggedMessage> = emptyList(),
) {
    companion object : Shape<CanonicalRequest>() {
        private val system = optional("system", Values.STRING)
        private val model = optional("model", ModelRefShape.asValue)
        private val cacheKey = optional("cacheKey", Values.STRING)
        private val toolChoice = optional("toolChoice", Values.STRING)
        private val tools = list("tools", LoggedTool.asValue)
        private val messages = list("messages", LoggedMessage.asValue)

        override fun write(value: CanonicalRequest, out: FieldWriter) {
            out[system] = value.system
            out[model] = value.model
            out[cacheKey] = value.cacheKey
            out[toolChoice] = value.toolChoice
            out[tools] = value.tools
            out[messages] = value.messages
        }

        override fun read(fields: FieldReader) =
            CanonicalRequest(fields[system], fields[model], fields[cacheKey], fields[toolChoice], fields[tools], fields[messages])
    }
}

/**
 * The canonical bytes of a request and their digest (`docs/design/log-as-source-detail.md` 2.1): two requests are the
 * same exactly when their canonical bytes are. The form is
 * `{"system","model","cacheKey","toolChoice","tools":[ToolJson],"messages":[m]}`, absent values left out, so a null
 * and an empty string differ, as do every other two values a `ModelRequest` can tell apart (but an image's bytes,
 * which count through their hash). `model.request.digest` is [digest] of the request as sent.
 */
internal object ModelRequestCodec {
    const val DIGEST_PREFIX = "sha256:"

    /** [request] in canonical form. */
    fun canonicalForm(request: ModelRequest): CanonicalRequest {
        val named = ArrayList<Pair<ModelImage, LoggedImage>>()
        val image = { value: ModelImage ->
            named.firstOrNull { it.first === value }?.second
                ?: LoggedImage.describe(value).also { named += value to it }
        }
        return CanonicalRequest(
            system = request.system,
            model = request.modelRef,
            cacheKey = request.promptCacheKey,
            toolChoice = request.toolChoice,
            tools = request.tools.map(LoggedTool::of),
            messages = request.messages.map { LoggedMessage.of(it, image) },
        )
    }

    /** The canonical bytes of [request]: compact JSON in UTF-8. */
    fun canonical(request: ModelRequest): ByteArray =
        CanonicalRequest.encode(canonicalForm(request)).toString().encodeToByteArray()

    /** `"sha256:<hex>"` of [canonical]'s bytes. */
    fun digest(request: ModelRequest): String = digestOf(canonical(request))

    /** `"sha256:<hex>"` of canonical bytes already made. */
    fun digestOf(canonical: ByteArray): String = DIGEST_PREFIX + sha256Hex(canonical)
}
