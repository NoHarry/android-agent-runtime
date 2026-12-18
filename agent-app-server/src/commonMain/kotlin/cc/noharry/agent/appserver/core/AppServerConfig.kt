package cc.noharry.agent.appserver.core

import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.session.CompactionStrategy
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.transport.HttpTransport
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** Configuration for the single unified pure-KMP [AppServer] production host. */
@ExperimentalAppServerApi
class AppServerConfig(
    val store: SessionStore,
    val clientFactory: WireModelClientFactory,
    val serverName: String = "agent-app-server",
    val serverVersion: String = "1.0.0",
    val profileId: String = "default",
    val profilePolicy: ProfilePermissionPolicy = ProfilePermissionPolicy(),
    val initialApprovalMode: ApprovalMode? = null,
    val initialProviderId: String = "default",
    val initialBaseUrl: String = "http://127.0.0.1:8080/v1",
    val initialWire: String = "chat_completions",
    val initialModel: String = "default",
    val initialApiKey: String? = null,
    val initialHeaders: Map<String, String> = emptyMap(),
    val officialProviderIds: Set<String> = emptySet(),
    val officialEndpoints: List<OfficialProviderEndpoint> = emptyList(),
    val envLookup: (String) -> String? = { null },
    val httpTransport: HttpTransport? = null,
    val remoteModelListFetcher: (suspend (String, String, Map<String, String>) -> List<String>)? = null,
    val configFileReader: (suspend () -> ByteArray?)? = null,
    val configFileWriter: (suspend (ByteArray) -> Unit)? = null,
    val configPublishValidator: (suspend (ConfigSnapshotDto) -> Unit)? = null,
    val systemInstructions: String = "",
    val toolProviders: List<ToolProvider> = emptyList(),
    val completionHooks: List<CompletionHook> = emptyList(),
    val contextContributors: List<ContextContributor> = emptyList(),
    val compactionStrategy: CompactionStrategy? = null,
    val turnLifecycleHooks: List<HostTurnLifecycleHook> = emptyList(),
    val plugins: List<AppServerPlugin> = emptyList(),
    val metricsExporter: (suspend (SessionStore, TreeId, SessionId) -> String)? = null,
    val outboundChannelCapacity: Int = ServerConnectionSession.DEFAULT_OUTBOUND_CAPACITY,
    val durableChannelCapacity: Int = ServerConnectionSession.DEFAULT_DURABLE_CAPACITY,
    val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    val enforcedSandboxMode: SandboxMode? = null,
    val providerTrustLevels: Map<String, ToolExecutionTrustLevel> = emptyMap(),
    val requiredProviderIds: Set<String> = emptySet(),
    val defaultMaxRounds: Int? = null,
    val defaultMaxToolCallsPerTurn: Int? = null,
    val defaultReasoningEffort: String? = null,
    val maxHistoryChars: Int? = null,
    val trustedAutoApproveProviderIds: Set<String> = emptySet(),
    val maxSubagentDepth: Int = 1,
    val maxConcurrentSubagents: Int = 6,
    val swarmConfig: SwarmHostConfig = SwarmHostConfig(),
)
