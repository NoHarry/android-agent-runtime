package cc.noharry.agent.spi

/** Policy governing OS-level command sandboxing. */
enum class SandboxMode {
    /** Use OS isolation when available on this host; fall back to unsandboxed execution with an explicit warning. */
    AUTO,
    /** Fail closed if OS isolation cannot be enforced on this host. */
    STRICT,
    /** Explicitly disable OS sandboxing (e.g. inside an already isolated container or benchmark harness). */
    OFF,
}

/** Observed OS sandbox capability on the current host environment. */
data class SandboxCapabilities(
    val available: Boolean,
    val backendName: String,
    val supportsFilesystemIsolation: Boolean = false,
    val supportsNetworkIsolation: Boolean = false,
    val reason: String? = null,
)

/** Host-agnostic command launch request passed into an [ExecutionSandbox]. */
data class SandboxCommandSpec(
    val command: List<String>,
    val workingDirectory: String,
    val writableRoots: List<String> = emptyList(),
    val environment: Map<String, String> = emptyMap(),
    val allowNetwork: Boolean = true,
) {
    init {
        require(command.isNotEmpty()) { "Sandbox command must not be empty." }
    }
}

/** Concrete command vector and environment returned by an [ExecutionSandbox]. */
data class PreparedSandboxCommand(
    val command: List<String>,
    val workingDirectory: String,
    val environment: Map<String, String>,
    val sandboxed: Boolean,
    val backendName: String,
    val warning: String? = null,
)

/** Thrown when [SandboxMode.STRICT] is requested on a host whose sandbox backend is unavailable. */
class SandboxUnavailableException(
    override val message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Cross-platform OS execution sandbox SPI for host command runners (Linux bubblewrap/landlock,
 * macOS Seatbelt, Windows AppContainer, or remote container sandboxes).
 */
interface ExecutionSandbox {
    fun capabilities(): SandboxCapabilities

    fun prepare(spec: SandboxCommandSpec, mode: SandboxMode = SandboxMode.AUTO): PreparedSandboxCommand
}
