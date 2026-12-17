package cc.noharry.agent.appserver.protocol

import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** Single-text request payload used by extension RPCs (`ImageModelRequests`, `SettingsRequests`). */
@Serializable
data class TextParams(val text: String)

/** Built-in host feature flag identifiers advertised in [InitializeResult.features]. */
object ServerFeatures {
    const val PLANS = "plans"
    const val ANDROID_USE = "androidUse"
    const val DEVICE_MEDIA = "deviceMedia"
    const val CARDS = "cards"
    const val FILE_WRITING = "fileWriting"
    const val WEB = "web"
    const val SCRIPTS = "scripts"
    const val SUBAGENTS = "subagents"
    const val MEMORY = "memory"
}

/** Extension UI confirmation mode option used by settings views. */
@Serializable
enum class ConfirmationMode(
    val label: String,
    val shortLabel: String,
    val warning: Boolean = false,
) {
    ASK_EVERY_TIME("Ask every time", "Ask"),
    ALLOW_CONFIRMED_DOMAINS("Allow confirmed domains", "Domains"),
    ALLOW_ALL_SESSION("Allow all", "Allow all", warning = true),
    DENY_ALL("Deny all", "Deny all"),
}

/** Extension state section contract shared by host-extension payloads (zero legacy thread/snapshot state). */
@Serializable
sealed interface StateSection {
    val key: String get() = this::class.simpleName.orEmpty()
}

/** App-defined extension state payload decoded lazily by serializer. */
@Serializable
@SerialName("extension")
data class ExtensionSection(val name: String, val data: JsonObject = JsonObject(emptyMap())) : StateSection {
    override val key: String get() = "extension:$name"

    @Transient
    private val decoded = AtomicMap<KSerializer<*>, Any>()

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> value(serializer: KSerializer<T>): T =
        decoded.getOrPut(serializer) { ProtocolJson.decodeFromJsonElement(serializer, data) } as T

    companion object {
        fun <T> of(name: String, serializer: KSerializer<T>, value: T): ExtensionSection =
            ExtensionSection(name, ProtocolJson.encodeToJsonElement(serializer, value).jsonObject)
    }
}

/** Live run activity status formatted by [cc.noharry.agent.appserver.protocol.view.RunText]. */
@Serializable
enum class RunActivity {
    @SerialName("idle") IDLE,
    @SerialName("starting") STARTING,
    @SerialName("working") WORKING,
    @SerialName("thinking") THINKING,
    @SerialName("runningTool") RUNNING_TOOL,
    @SerialName("waitingForApproval") WAITING_FOR_APPROVAL,
    @SerialName("blocked") BLOCKED,
    @SerialName("failed") FAILED,
    @SerialName("stopped") STOPPED,
}

/** Terminal run outcome formatted by [cc.noharry.agent.appserver.protocol.view.RunText]. */
@Serializable
enum class RunOutcome {
    @SerialName("completed") COMPLETED,
    @SerialName("partial") PARTIAL,
    @SerialName("blocked") BLOCKED,
    @SerialName("replayFailed") REPLAY_FAILED,
    @SerialName("failed") FAILED,
    @SerialName("stopped") STOPPED,
}

/** Summary of a completed run and its elapsed duration in milliseconds. */
@Serializable
data class RunResult(val outcome: RunOutcome, val durationMs: Long)
