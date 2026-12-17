package cc.noharry.agent.models

/**
 * Canonical wire protocol identifiers aligned with `@mariozechner/pi-ai`'s `KnownApi`,
 * plus open extensibility for custom adapters registered in [ModelClientRegistry].
 */
object ModelApi {
    const val OPENAI_COMPLETIONS: String = "openai-completions"
    const val OPENAI_RESPONSES: String = "openai-responses"
    const val AZURE_OPENAI_RESPONSES: String = "azure-openai-responses"
    const val OPENAI_CODEX_RESPONSES: String = "openai-codex-responses"
    const val ANTHROPIC_MESSAGES: String = "anthropic-messages"
    const val GOOGLE_GENERATIVE_AI: String = "google-generative-ai"
    const val GOOGLE_VERTEX: String = "google-vertex"
    /** Compatibility ID for Mistral Chat Completions. This adapter sends POST /v1/chat/completions. */
    const val MISTRAL_CONVERSATIONS: String = "mistral-conversations"
    const val BEDROCK_CONVERSE_STREAM: String = "bedrock-converse-stream"

    val KNOWN: Set<String> = setOf(
        OPENAI_COMPLETIONS,
        OPENAI_RESPONSES,
        AZURE_OPENAI_RESPONSES,
        OPENAI_CODEX_RESPONSES,
        ANTHROPIC_MESSAGES,
        GOOGLE_GENERATIVE_AI,
        GOOGLE_VERTEX,
        MISTRAL_CONVERSATIONS,
        BEDROCK_CONVERSE_STREAM,
    )

    /** Normalizes common shorthand aliases (e.g. `chat_completions`, `responses`, `messages`, `gemini`, `bedrock`). */
    fun normalize(raw: String): String = when (raw.trim().lowercase()) {
        "openai-completions", "chat_completions", "openai_completions", "openai" -> OPENAI_COMPLETIONS
        "openai-responses", "responses", "openai_responses" -> OPENAI_RESPONSES
        "azure-openai-responses", "azure_openai_responses", "azure-responses" -> AZURE_OPENAI_RESPONSES
        "openai-codex-responses", "openai_codex_responses", "codex", "codex-responses" -> OPENAI_CODEX_RESPONSES
        "anthropic-messages", "messages", "anthropic_messages", "anthropic" -> ANTHROPIC_MESSAGES
        "google-generative-ai", "google_generative_ai", "gemini", "google" -> GOOGLE_GENERATIVE_AI
        "google-vertex", "google_vertex", "vertex" -> GOOGLE_VERTEX
        "mistral-conversations", "mistral_conversations", "mistral" -> MISTRAL_CONVERSATIONS
        "bedrock-converse-stream", "bedrock_converse_stream", "bedrock", "bedrock-converse" -> BEDROCK_CONVERSE_STREAM
        else -> raw.trim().lowercase()
    }
}
