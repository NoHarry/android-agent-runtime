@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime
import cc.noharry.agent.spi.AgentPlugin
import cc.noharry.agent.spi.AgentProfile
import cc.noharry.agent.spi.AgentRuntime as EngineRuntime
import cc.noharry.agent.spi.ExecEngine
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.HookFailurePolicy
import cc.noharry.agent.spi.RuntimeContextProvider
import cc.noharry.agent.spi.RuntimeEvidenceConfig
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.RuntimeHookRegistration
import cc.noharry.agent.spi.RuntimeTurnObserver
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolMatcher
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.kernel.core.context.BootstrapPromptProvider
import cc.noharry.agent.kernel.core.context.BootstrapPromptResolver
import cc.noharry.agent.kernel.core.context.ContextBootstrapPromptResolver
import cc.noharry.agent.kernel.core.context.ContextCatalog
import cc.noharry.agent.kernel.core.context.ConversationCompactor
import cc.noharry.agent.kernel.core.context.HistoryCompactor
import cc.noharry.agent.runtime.ProtocolRules
import cc.noharry.agent.kernel.core.context.ProtocolTools
import cc.noharry.agent.kernel.core.context.SimpleBootstrapPromptResolver
import cc.noharry.agent.kernel.core.context.defaultContextCatalog
import cc.noharry.agent.kernel.core.context.validateHostSystemPrompt
import cc.noharry.agent.kernel.core.context.validateRunContext
import cc.noharry.agent.kernel.core.context.validateSceneRules
import cc.noharry.agent.kernel.core.loop.DEFAULT_MAX_MODEL_ROUNDS
import cc.noharry.agent.kernel.core.loop.DEFAULT_MAX_TOOL_CALLS_PER_RUN
import cc.noharry.agent.kernel.core.loop.DEFAULT_MODEL_RETRY_MAX_ATTEMPTS
import cc.noharry.agent.kernel.core.loop.LoopBudgetConfig
import cc.noharry.agent.runtime.LoopSettings
import cc.noharry.agent.kernel.core.loop.ModelRetryConfig
import cc.noharry.agent.kernel.core.plugin.ProfileCompiler
import cc.noharry.agent.kernel.core.plugin.RuntimeBlueprint
import cc.noharry.agent.kernel.core.plugin.RuntimeCapabilityDeclarations
import cc.noharry.agent.kernel.core.plugin.RuntimeCompositionMessages
import cc.noharry.agent.kernel.core.state.DEFAULT_MAX_ACTIVE_SESSIONS
import cc.noharry.agent.kernel.core.state.DEFAULT_MAX_QUEUED_RUNS_GLOBAL
import cc.noharry.agent.kernel.core.state.DEFAULT_MAX_QUEUED_RUNS_PER_SESSION
import cc.noharry.agent.kernel.core.state.ReliabilityRetentionPolicy
import cc.noharry.agent.kernel.core.state.ReliabilityStorage
import cc.noharry.agent.kernel.core.state.SessionRunSchedulerConfig
import cc.noharry.agent.kernel.core.state.defaultSessionRunSchedulerConfig
import cc.noharry.agent.kernel.core.tools.BackendToolExposure
import cc.noharry.agent.kernel.core.tools.ConcurrencyLimitedExecEngine
import cc.noharry.agent.kernel.core.tools.ConcurrencyLimitedModelClient
import cc.noharry.agent.kernel.core.tools.DEFAULT_MAX_CONCURRENT_MODEL_CALLS
import cc.noharry.agent.kernel.core.tools.DEFAULT_MAX_CONCURRENT_TOOL_CALLS
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.tools.ProviderConcurrencyLimiter
import cc.noharry.agent.kernel.core.tools.ToolActivationStore
import cc.noharry.agent.kernel.core.tools.ToolDomainIndexer
import cc.noharry.agent.runtime.ToolDomainNaming
import cc.noharry.agent.kernel.core.tools.ToolProviderRegistry
import cc.noharry.agent.kernel.core.tools.WORKSPACE_TOOL_NAMES
import cc.noharry.agent.runtime.DefaultTraceRedactor
import cc.noharry.agent.runtime.StandardTraceRedactor
import cc.noharry.agent.runtime.TraceRedactor
import cc.noharry.agent.runtime.TraceVisibilityConfig
import cc.noharry.agent.policy.PolicyEngine
import cc.noharry.agent.policy.PolicyRule
import cc.noharry.agent.runtime.reliability.InternalRuntimeEvidenceConfig
import cc.noharry.agent.runtime.reliability.validateRuntimeEvidenceConfig
import cc.noharry.agent.runtime.run.BlueprintCapabilities
import cc.noharry.agent.runtime.run.DEFAULT_HOOK_DRAIN_TIMEOUT_MILLIS
import cc.noharry.agent.runtime.run.DEFAULT_HOOK_TIMEOUT_MILLIS
import cc.noharry.agent.runtime.run.PolicyConfigException
import cc.noharry.agent.runtime.run.PolicyConfigLoader
import cc.noharry.agent.runtime.run.PolicyHookAdapter
import cc.noharry.agent.runtime.run.RuntimeHookChain
import cc.noharry.agent.runtime.run.RuntimeMemoryStore
import cc.noharry.agent.runtime.run.RuntimeProfileAdapter
import cc.noharry.agent.runtime.workspace.ContextMaterializerRouter
import cc.noharry.agent.runtime.workspace.FileBackedMaterializerSchemaCache
import cc.noharry.agent.runtime.workspace.MaterializerSchemaCacheStore
import cc.noharry.agent.runtime.workspace.MemoryWorkspace
import cc.noharry.agent.vfs.VfsFileSystem
import cc.noharry.agent.vfs.VfsPathResolver
import cc.noharry.agent.vfs.VfsReadResult
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

class AgentRuntimeBuilder {
    companion object {
        /** Host factory. Production callsites must use this instead of the constructor. */
        @JvmStatic
        fun create(): AgentRuntimeBuilder = AgentRuntimeBuilder()
    }

    private constructor()

    internal val declarations = RuntimeCapabilityDeclarations.Collector()
    internal val providerTrustLevels = linkedMapOf<String, ToolExecutionTrustLevel>()
    internal val plugins = mutableListOf<AgentPlugin>()
    internal var profile: AgentProfile? = null
    internal var configuredModel: ModelClient? = null
    internal var threadStorageRoot: File? = null
    internal var inMemoryStorage: Boolean = false
    private var logStorageFactory: cc.noharry.agent.runtime.log.store.LogStorageFactory? = null
    internal var workspaceRoot: File? = null
    internal var virtualWorkspace: VfsFileSystem? = null
    internal val runtimeWorkspaces = linkedMapOf<String, RuntimeWorkspaceRef>()
    internal var defaultWorkspaceId: String? = null
    internal var confirmationTemplate: ConfirmationTemplate? = null
    internal var reliabilityStorageRoot: File? = null
    internal var reliabilityRetentionPolicy: ReliabilityRetentionPolicy = ReliabilityRetentionPolicy()
    /** Validated host evidence config from experimental [runtimeEvidence]; null = disabled. */
    internal var evidenceConfig: InternalRuntimeEvidenceConfig? = null
    internal var traceVisibilityConfig: TraceVisibilityConfig = TraceVisibilityConfig()
    internal var traceRedactor: TraceRedactor = DefaultTraceRedactor
    internal var nowEpochMillis: () -> Long = { System.currentTimeMillis() }
    internal val policyRules = mutableListOf<PolicyRule>()
    internal val policyConfigJsons = mutableListOf<String>()
    internal val policyConfigFiles = mutableListOf<File>()
    internal val policyConfigPaths = mutableListOf<String>()
    internal val hooks = mutableListOf<PendingRuntimeHookRegistration>()
    internal var hookTimeoutMillis: Long = DEFAULT_HOOK_TIMEOUT_MILLIS
    internal var hookDrainTimeoutMillis: Long = DEFAULT_HOOK_DRAIN_TIMEOUT_MILLIS
    internal var hostSystemPrompt: String? = null
    internal var runContext: String = ""
    internal var loopBudget: LoopBudgetConfig = LoopBudgetConfig()
    internal var contextInputTokenThreshold: Long? = null
    internal var contextWindowTokens: Long? = null
    internal var maxConcurrentToolCalls: Int = DEFAULT_MAX_CONCURRENT_TOOL_CALLS
    internal var maxConcurrentModelCalls: Int = DEFAULT_MAX_CONCURRENT_MODEL_CALLS
    internal var sessionRunSchedulerConfig: SessionRunSchedulerConfig = defaultSessionRunSchedulerConfig()
    internal var modelRetryConfig: ModelRetryConfig = ModelRetryConfig()
    /** Pre-0.6 conversation paths outside the storage root to delete once on upgrade ([legacyCleanup]). */
    internal val legacyCleanupTargets = mutableListOf<cc.noharry.agent.runtime.log.LegacyDataCleanup.Target>()
    internal var agentsMdContent: String? = null
    internal val sceneRules = mutableMapOf<String, String>()
    internal val hostSkills = mutableListOf<HostSkill>()
    internal var sessionActivationInheritance: Boolean = false
    internal var historyLimit: Int = cc.noharry.agent.kernel.core.loop.DEFAULT_HISTORY_LIMIT_BYTES
    internal val secretSources = mutableListOf<() -> Collection<String>>()
    internal val hostProjections = mutableListOf<cc.noharry.agent.runtime.log.HostRegistration>()
    internal val registeredCloseables = mutableListOf<AutoCloseable>()

    /** The settings of the log store this build opens anew: a test's (a writer that commits only at flush points). */
    internal var logSettings: cc.noharry.agent.runtime.log.LogSettings = cc.noharry.agent.runtime.log.LogSettings()
    internal var subagents: Subagents? = null
    internal var webSearchProvider: WebSearchProvider? = null
    internal var webFetchFallback: WebFetchFallback? = null
    internal var loopSettings: LoopSettings = LoopSettings()
    internal var lessons: Boolean = true
    internal var toolDomains: ToolDomainNaming = ToolDomainIndexer.CONVENTIONS
    internal var protocolRules: ProtocolRules = ProtocolRules.DEFAULT
    internal var toolArguments: ToolArguments = ToolArguments.AS_WRITTEN
    internal var deferredBackendTools: Boolean = false
    internal var nativeDeferredTools: Boolean = false
    internal var runContextAsSystem: Boolean = false
    internal var networkConfirmationPolicy: NetworkToolConfirmationPolicy = NetworkToolConfirmationPolicy.REQUIRE_PER_HOST
    internal var nativeWebFetchEnabled: Boolean = true
    internal var disabledNativeTools: Set<String> = emptySet()

    fun model(client: ModelClient): AgentRuntimeBuilder = apply {
        configuredModel = client
        declarations.modelClient(client)
    }

    /** Registers tools implemented by the host or a connected MCP server. */
    fun tools(vararg providers: ToolProvider): AgentRuntimeBuilder = tools(providers.toList())

    fun tools(providers: List<ToolProvider>): AgentRuntimeBuilder = apply {
        providers.forEach(declarations::toolProvider)
    }

    fun skills(vararg skills: HostSkill): AgentRuntimeBuilder = apply { hostSkills += skills }

    /**
     * Keeps the threads' session logs in one database in [directory] (`log.db`), independently of the optional
     * workspace. [directory] is owned exclusively by the SDK's log store (`log.db`, WAL/SHM files, `writer.lock`,
     * salvage backups, and operational markers) — do not mix unrelated host files into it. Strict pre-0.6 SDK
     * conversation files there are cleaned up automatically on open (including after downgrade-then-upgrade). Use a
     * storage directory from only one process to write; runtimes in that process share it. The log holds original
     * messages, reasoning and images, with the credentials named by [redact] replaced.
     */
    fun storage(directory: File): AgentRuntimeBuilder = apply {
        threadStorageRoot = directory
        inMemoryStorage = false
    }

    /**
     * Keeps the threads' session logs in memory instead of on disk (D1). Intended for tests and pure JVM hosts that
     * explicitly opt out of persistence; Android apps should use `AndroidAgentRuntime.builder(context)` (which persists
     * under `noBackupFilesDir/agent-runtime/conversations`). At most 16 idle threads are retained in memory; oldest
     * idle conversations are evicted when the thread count or byte budget is exceeded.
     */
    fun inMemory(): AgentRuntimeBuilder = apply {
        threadStorageRoot = null
        inMemoryStorage = true
    }

    /** The round, tool, time, context and retry budgets for turns. */
    fun limits(limits: LoopLimits): AgentRuntimeBuilder = apply {
        loopBudget(limits.maxModelRounds, limits.maxToolCallsPerTurn, limits.maxWallClockMillis)
        limits.contextWindowTokens?.let { contextWindow(it, limits.compactionThresholdRatio) }
        modelRetry(limits.modelRetryAttempts, limits.retryInitialBackoffMillis, limits.retryMaxBackoffMillis, limits.fallbackModels)
        loopSettings = loopSettings.withLimits(limits)
    }

    internal fun modelClient(client: ModelClient): AgentRuntimeBuilder = model(client)

    /** Sets the immutable profile identity compiled through [ProfileCompiler]. */
    @ExperimentalAgentRuntimeApi
    internal fun profile(profile: AgentProfile): AgentRuntimeBuilder = apply {
        this.profile = profile
    }

    /** Installs one trusted, host-packaged plugin into the single runtime Kernel. */
    @ExperimentalAgentRuntimeApi
    internal fun plugin(plugin: AgentPlugin): AgentRuntimeBuilder = apply {
        plugins += plugin
    }

    /** Registers a generic [ToolProvider]. Canonical capability is [cc.noharry.agent.spi.AgentCapabilities.TOOL_PROVIDER]. */
    internal fun toolProvider(provider: ToolProvider): AgentRuntimeBuilder = apply {
        declarations.toolProvider(provider)
    }

    /** Registers a [ToolProvider] with an explicit [ToolExecutionTrustLevel] for policy resolution. */
    internal fun toolProvider(
        provider: ToolProvider,
        trustLevel: ToolExecutionTrustLevel,
    ): AgentRuntimeBuilder = apply {
        declarations.toolProvider(provider)
        providerTrustLevels[provider.providerId] = trustLevel
    }

    /** Assigns an explicit [ToolExecutionTrustLevel] to a registered provider ID. */
    internal fun toolProviderTrustLevel(
        providerId: String,
        trustLevel: ToolExecutionTrustLevel,
    ): AgentRuntimeBuilder = apply {
        require(providerId.isNotBlank()) { "providerId must not be blank." }
        providerTrustLevels[providerId] = trustLevel
    }

    /** Registers generic [ToolProvider]s. Canonical capability is [cc.noharry.agent.spi.AgentCapabilities.TOOL_PROVIDER]. */
    internal fun toolProviders(providers: List<ToolProvider>): AgentRuntimeBuilder = apply {
        providers.forEach(declarations::toolProvider)
    }

    /**
     * Registers a pre-model [RuntimeContextProvider].
     * IDs must be unique; implementations live outside `agent-runtime`.
     */
    fun contextProvider(provider: RuntimeContextProvider): AgentRuntimeBuilder = apply {
        declarations.contextProvider(provider)
    }

    /**
     * Registers a [RuntimeTurnObserver] for pre-model / terminal hooks.
     * IDs must be unique; implementations live outside `agent-runtime`.
     */
    @ExperimentalAgentRuntimeApi
    fun turnObserver(observer: RuntimeTurnObserver): AgentRuntimeBuilder = apply {
        declarations.turnObserver(observer)
    }

    /**
     * The driver the session log uses for [storage] (`docs/design/log-as-source-detail.md` 1.2);
     * `AndroidAgentRuntime.builder` sets the platform's SQLite.
     */
    /** @suppress */
    @cc.noharry.agent.spi.InternalAgentRuntimeApi
    fun storageDriver(factory: cc.noharry.agent.runtime.log.store.LogStorageFactory): AgentRuntimeBuilder = apply {
        logStorageFactory = factory
    }

    /**
     * Pre-0.6 conversation paths outside this [storage] root (`docs/design/log-as-source-detail.md` section 8, D2) to
     * delete once when the store opens, each paired with its allowed ancestor base for symlink safety.
     */
    /** @suppress */
    @cc.noharry.agent.spi.InternalAgentRuntimeApi
    fun legacyCleanup(targets: List<Pair<File, File>>): AgentRuntimeBuilder = apply {
        targets.forEach { (path, base) -> legacyCleanupTargets += cc.noharry.agent.runtime.log.LegacyDataCleanup.Target(path, base) }
    }

    /**
     * Registers an [AutoCloseable] whose lifecycle is owned by the built runtime.
     * Released idempotently when the runtime closes, or if [build] / [buildStore] fails before returning.
     */
    /** @suppress */
    @cc.noharry.agent.spi.InternalAgentRuntimeApi
    fun registerCloseable(resource: AutoCloseable): AgentRuntimeBuilder = apply {
        registeredCloseables += resource
    }

    internal fun logStorageDriver(): cc.noharry.agent.runtime.log.store.LogStorageFactory =
        cc.noharry.agent.runtime.log.store.LogStorageDrivers.choose(threadStorageRoot, logStorageFactory)

    fun workspaceRoot(root: File): AgentRuntimeBuilder = apply {
        workspaceRoot = root
        val workspace = VfsFileSystem.singleFileRoot(root)
        virtualWorkspace = workspace
        registerWorkspace(RuntimeWorkspaceRef(DEFAULT_WORKSPACE_ID, workspace), makeDefault = true)
    }

    /** Uses a host-configured semantic-free VFS workspace. */
    fun virtualWorkspace(workspace: VfsFileSystem): AgentRuntimeBuilder = apply {
        workspaceRoot = null
        virtualWorkspace = workspace
        registerWorkspace(RuntimeWorkspaceRef(DEFAULT_WORKSPACE_ID, workspace), makeDefault = true)
    }

    /** Registers a host workspace selectable by `AgentRequest.workspaceId`. */
    fun workspace(ref: RuntimeWorkspaceRef): AgentRuntimeBuilder = apply {
        registerWorkspace(ref, makeDefault = defaultWorkspaceId == null)
    }

    /** Sets the default workspace id used when a request does not select one. */
    fun defaultWorkspace(workspaceId: String): AgentRuntimeBuilder = apply {
        require(workspaceId.isNotBlank()) { "workspaceId must not be blank." }
        defaultWorkspaceId = workspaceId
    }

    internal fun confirmationOnRun(
        expiresInMillis: Long = DEFAULT_CONFIRMATION_TIMEOUT_MILLIS,
    ): AgentRuntimeBuilder = apply {
        confirmationTemplate = ConfirmationTemplate(expiresInMillis)
    }

    /**
     * Host/test injectable wall clock for referenceTime and runtime timers.
     * Required for deterministic temporal event Runtime E2E (validTime vs learnedAt).
     */
    @ExperimentalAgentRuntimeApi
    internal fun nowEpochMillis(clock: () -> Long): AgentRuntimeBuilder = apply {
        nowEpochMillis = clock
    }

    /** Adds a host policy rule. */
    fun policyRule(rule: PolicyRule): AgentRuntimeBuilder = apply {
        policyRules += rule
    }

    /** Adds a host runtime hook. */
    @JvmOverloads
    fun hook(
        hook: RuntimeHook,
        matcher: ToolMatcher = ToolMatcher.All,
        timeoutMillis: Long? = null,
        failurePolicy: HookFailurePolicy = HookFailurePolicy.FAIL_CLOSED,
        id: String? = null,
    ): AgentRuntimeBuilder = apply {
        timeoutMillis?.let { require(it > 0) { "timeoutMillis must be positive." } }
        id?.let { require(it.isNotBlank()) { "hook id must not be blank." } }
        hooks += PendingRuntimeHookRegistration(
            hook = hook,
            matcher = matcher,
            timeoutMillis = timeoutMillis,
            failurePolicy = failurePolicy,
            registrationId = id?.trim(),
        )
    }

    /** Sets the pre-hook timeout in milliseconds. */
    @ExperimentalAgentRuntimeApi
    internal fun hookTimeoutMillis(timeoutMillis: Long): AgentRuntimeBuilder = apply {
        require(timeoutMillis > 0) { "hookTimeoutMillis must be positive." }
        hookTimeoutMillis = timeoutMillis
    }

    /** Sets the bounded close drain timeout for in-flight async post-tool hooks. */
    internal fun hookDrainTimeoutMillis(timeoutMillis: Long): AgentRuntimeBuilder = apply {
        require(timeoutMillis >= 0) { "hookDrainTimeoutMillis must be non-negative." }
        hookDrainTimeoutMillis = timeoutMillis
    }

    /** Appends host instructions after the internal protocol prompt. */
    internal fun systemPrompt(text: String): AgentRuntimeBuilder = instructions(text)

    fun instructions(text: String): AgentRuntimeBuilder = apply {
        validateHostSystemPrompt(text)
        hostSystemPrompt = text.takeIf { it.isNotBlank() }
    }

    /**
     * Host context for this runtime's runs (a conversation recap, the previous exchange, instructions picked for the
     * request), sent as a user message right after each run's input instead of in [systemPrompt]. Keeping what changes
     * from run to run out of the system prompt lets the provider's prompt cache keep the system prompt and the tool list
     * across runs. At most 16 KiB.
     */
    fun runContext(text: String): AgentRuntimeBuilder = apply {
        validateRunContext(text)
        runContext = text
    }

    /** Supplies an explicit in-memory `/AGENTS.md` fallback. Prefer a real workspace file. */
    fun agentsMd(content: String): AgentRuntimeBuilder = apply {
        agentsMdContent = content.takeIf { it.isNotBlank() }
    }

    /**
     * Rules for runs in [scene]: the system prompt carries [content] under the current scene, and a run in another
     * scene doesn't see it. Up to 16 KiB, like the host prompt; blank content removes the scene's rules.
     */
    fun sceneAgentsMd(scene: String, content: String): AgentRuntimeBuilder = apply {
        require(scene.isNotBlank()) { "A scene's rules need the scene's name." }
        if (content.isBlank()) {
            sceneRules.remove(scene)
        } else {
            validateSceneRules(scene, content)
            sceneRules[scene] = content
        }
    }

    /** Registers a host-provided skill for progressive disclosure. */
    internal fun skill(hostSkill: HostSkill): AgentRuntimeBuilder = apply {
        hostSkills += hostSkill
    }

    /**
     * A thread's run starts with the backend tools its thread's last run carried as it ended with its result, as the
     * thread's log records them, so the model can call one again without searching and the tool list (and the
     * provider's prompt cache over it) carries over, across runtimes on one storage root and across restarts. Tools found
     * by memory hints are not carried; past 64 tools the newest 32 are. A carried tool whose provider a run does not have
     * is refused as unavailable and keeps its place for later runs; one whose provider changed its schema is offered
     * with the new schema.
     */
    fun sessionActivationInheritance(enabled: Boolean = true): AgentRuntimeBuilder = apply {
        sessionActivationInheritance = enabled
    }

    /**
     * Names values that are credentials (model service keys, MCP and A2A tokens): every occurrence of one in a
     * conversation's log, in any form a request or a tool could carry it (as given, JSON-escaped, percent-encoded or in
     * base64), is kept as `[redacted]`, model-visible text included, so it is never stored and never sent to the model
     * again. [values] is read when the runtime is built and then off the turn's path, at most once a second while the
     * runtime writes; a value it gives that is shorter than 8 characters is ignored, and one that throws keeps what it
     * gave last.
     */
    fun redact(values: () -> Collection<String>): AgentRuntimeBuilder = apply {
        secretSources += values
    }

    /**
     * Keeps [projection]'s state over every thread's log ([threads]) and the storage's host log ([hostStream]), read with
     * `AgentThread.read` and `HostLog.read`. Runtimes on one storage root registering one id, version and class on the
     * same logs share its state; another version, class or set of logs under its id fails [build].
     */
    @ExperimentalAgentRuntimeApi
    @JvmOverloads
    fun projection(
        projection: cc.noharry.agent.spi.LogProjection<*>,
        threads: Boolean = true,
        hostStream: Boolean = false,
    ): AgentRuntimeBuilder = apply {
        require(threads || hostStream) { "A projection reads the thread logs, the host log or both." }
        hostProjections += cc.noharry.agent.runtime.log.HostRegistration.of(projection, threads, hostStream)
    }

    /**
     * A memory guard on each thread's history, not the working limit (4 MiB unless set): when a turn starts and the
     * history is past [maxBytes], the earlier turns lose their images, then the oldest go, down to half of it, and the
     * model no longer sees them. Images, reasoning, thinking signatures and other replayable fields count. Keep it well
     * above what the context window holds before compaction ([LoopLimits.contextWindowTokens]), which summarises the
     * oldest turns instead of dropping them.
     */
    fun historyLimit(maxBytes: Int): AgentRuntimeBuilder = apply {
        require(maxBytes > 0) { "maxBytes must be positive" }
        historyLimit = maxBytes
    }

    /**
     * Offers spawn_agent / wait_agent / cancel_agent, backed by [subagents], which the host shares across the runtimes
     * it builds (children outlive runs). Needs a workspace. A child's own runtime gets the same instance, so its tool
     * list matches its parent's; [SubagentConfig.maxDepth] refuses a child's spawn. Stored runtimes use the same root;
     * runtimes without storage sharing this instance share one memory store and its thread admission. The instance
     * keeps a lease while children finish and reports await delivery; close it when the host service stops.
     */
    fun subagents(subagents: Subagents): AgentRuntimeBuilder = apply {
        this.subagents = subagents
    }

    /**
     * Offers the native web_search tool, backed by [provider] (e.g. a provider's search API): queries and results
     * reach the model and the event log, unlike a provider's server-side search, which the host should then turn
     * off. Null offers no web_search.
     */
    @ExperimentalAgentRuntimeApi
    fun webSearch(provider: WebSearchProvider?): AgentRuntimeBuilder = apply {
        webSearchProvider = provider
    }

    /**
     * What the loop judges about content in the host's users' language and its domain, and its timing ([LoopSettings]):
     * which final answers only announce what the agent will do, what lessons are about and how many reach a run, which
     * failed tool results are a service's answer, how long context providers have. A subagent's runtime, which the host
     * builds, takes its own.
     */
    @ExperimentalAgentRuntimeApi
    internal fun loopSettings(settings: LoopSettings): AgentRuntimeBuilder = settings(settings)

    fun settings(settings: LoopSettings): AgentRuntimeBuilder = apply {
        settings.limits?.let(::limits)
        loopSettings = settings.withLimits(settings.limits ?: loopSettings.resolvedLimits)
        imageInput(settings.imageInputEnabled)
        deferredBackendTools(settings.backendTools == BackendTools.SEARCH)
        nativeDeferredTools(settings.backendTools == BackendTools.NATIVE_DEFERRED)
        runContextAsSystem(settings.runContextAsSystem)
        lessons(settings.learnLessons)
        nativeWebFetchEnabled(settings.nativeWebFetchEnabled)
        disabledNativeTools(settings.disabledNativeTools)
        networkConfirmationPolicy(settings.networkConfirmationPolicy)
        hookTimeoutMillis(settings.hookTimeoutMillis)
        toolConcurrency(settings.concurrency.tools)
        modelConcurrency(settings.concurrency.models)
        sessionConcurrency(settings.concurrency.activeThreads, settings.concurrency.queuedPerThread, settings.concurrency.queuedTotal)
    }

    /**
     * Whether runs learn lessons (which tools did what was asked) and later runs get the fitting ones, including those
     * saved before; on by default when the runtime has a workspace to keep them in.
     */
    @ExperimentalAgentRuntimeApi
    internal fun lessons(enabled: Boolean): AgentRuntimeBuilder = apply {
        lessons = enabled
    }

    /**
     * The lines of the protocol section that tells the model how to use the runtime's tools ([ProtocolRules]): reword,
     * drop or add lines, such as the web search fallback offered when no search provider is set, or the folders the
     * workspace may be written in.
     */
    fun protocolRules(rules: ProtocolRules): AgentRuntimeBuilder = apply {
        protocolRules = rules
    }

    /**
     * What tools receive of the calls the model writes ([ToolArguments]): for a host that asks the model for fields no
     * tool takes. The session keeps each call as the model wrote it; tools, hooks, checks and events get [arguments]'
     * answer. A subagent's runtime, which the host builds, takes its own.
     */
    @ExperimentalAgentRuntimeApi
    fun toolArguments(arguments: ToolArguments): AgentRuntimeBuilder = apply {
        toolArguments = arguments
    }

    /** How tools are grouped into the areas the prompt lists for the model ([ToolDomainNaming]). */
    fun toolDomains(naming: ToolDomainNaming): AgentRuntimeBuilder = apply {
        toolDomains = naming
    }

    /**
     * Gets a page through [fallback] (e.g. a provider's fetch API) when web_fetch's own request was refused or failed;
     * the result says where it came from (`via`). Works with or without [webSearch]. Null keeps web_fetch to the device's
     * own requests.
     */
    @ExperimentalAgentRuntimeApi
    fun webFetchFallback(fallback: WebFetchFallback?): AgentRuntimeBuilder = apply {
        webFetchFallback = fallback
    }

    /**
     * Keeps backend tools out of the model's tool list, as Codex defers tools behind tool_search: search_tools results
     * and a tools-ready message for the run carry their schemas, and the model calls them through `call_tool`. The tool
     * list then stays the same for a whole session, so finding a tool mid-run no longer makes the session history miss
     * the provider's prompt cache. Hooks, policy, confirmation and events still see the real tool.
     */
    @ExperimentalAgentRuntimeApi
    internal fun deferredBackendTools(enabled: Boolean = true): AgentRuntimeBuilder = apply {
        deferredBackendTools = enabled
    }

    /**
     * Keeps the tool list stable with the provider's own mid-conversation tool changes instead of `call_tool`: backend
     * tools are declared `defer_loading` (no input cost) and loaded by `tool_addition` system messages as they are found,
     * so the model calls them natively with schema-checked arguments. Only for providers that support it, such as
     * DeepSeek's official Anthropic endpoint (gateways may drop the fields). Takes precedence over
     * [deferredBackendTools].
     */
    @ExperimentalAgentRuntimeApi
    internal fun nativeDeferredTools(enabled: Boolean = true): AgentRuntimeBuilder = apply {
        nativeDeferredTools = enabled
    }

    /**
     * Sends [runContext] as a system message in history instead of a user message: the same prompt-cache behavior with
     * system weight. Only for providers that accept system messages after the first turn (DeepSeek; not Anthropic's own
     * API).
     */
    @ExperimentalAgentRuntimeApi
    internal fun runContextAsSystem(enabled: Boolean = true): AgentRuntimeBuilder = apply {
        runContextAsSystem = enabled
    }

    /** Sets native loop budgets. */
    internal fun loopBudget(
        maxModelRounds: Int = DEFAULT_MAX_MODEL_ROUNDS,
        maxToolCallsPerRun: Int = DEFAULT_MAX_TOOL_CALLS_PER_RUN,
        maxWallClockMillis: Long? = null,
    ): AgentRuntimeBuilder = apply {
        loopBudget = LoopBudgetConfig(maxModelRounds, maxToolCallsPerRun, maxWallClockMillis, loopBudget.imageInputEnabled)
    }

    /**
     * Whether the model accepts image input (default true). When false, every image in a
     * request, such as a tool screenshot, becomes a text placeholder; the session log still keeps it.
     */
    internal fun imageInput(enabled: Boolean): AgentRuntimeBuilder = apply {
        loopBudget = loopBudget.copy(imageInputEnabled = enabled)
    }

    /**
     * Uses the model's context capacity for automatic compaction (default 80%).
     * Uses reported inclusive input tokens per model call, not billing totals; disables legacy
     * byte-triggered compaction/history trimming. Existing defaults remain when unset.
     */
    internal fun contextWindow(tokens: Long, compactionThresholdRatio: Double = 0.8): AgentRuntimeBuilder = apply {
        require(tokens > 0) { "Context window must be positive." }
        require(compactionThresholdRatio > 0.0 && compactionThresholdRatio <= 1.0) { "Compaction ratio must be in (0, 1]." }
        contextInputTokenThreshold = kotlin.math.ceil(tokens * compactionThresholdRatio).toLong().coerceAtLeast(1)
        contextWindowTokens = tokens
    }

    /** Sets the runtime-wide cap for concurrent tool executions. */
    internal fun toolConcurrency(
        maxConcurrentCalls: Int = 4,
    ): AgentRuntimeBuilder = apply {
        require(maxConcurrentCalls > 0) { "maxConcurrentCalls must be positive." }
        maxConcurrentToolCalls = maxConcurrentCalls
    }

    /**
     * Sets the runtime-wide cap for concurrent model completions, including history
     * compaction. The same wrapper is shared by the loop and [HistoryCompactor].
     */
    internal fun modelConcurrency(
        maxConcurrentCalls: Int = 4,
    ): AgentRuntimeBuilder = apply {
        require(maxConcurrentCalls > 0) { "maxConcurrentCalls must be positive." }
        maxConcurrentModelCalls = maxConcurrentCalls
    }

    /**
     * Sets process-local session/run admission budgets. All values must be positive.
     * `maxActiveSessions = 1` is the supported rollback setting. The scheduler is constructed
     * per runtime and ordinary-run admission is wired in-process; process-restored admission
     * remains deferred.
     */
    internal fun sessionConcurrency(
        maxActiveSessions: Int = DEFAULT_MAX_ACTIVE_SESSIONS,
        maxQueuedRunsPerSession: Int = DEFAULT_MAX_QUEUED_RUNS_PER_SESSION,
        maxQueuedRunsGlobal: Int = DEFAULT_MAX_QUEUED_RUNS_GLOBAL,
    ): AgentRuntimeBuilder = apply {
        require(maxActiveSessions > 0) { "maxActiveSessions must be positive." }
        require(maxQueuedRunsPerSession > 0) { "maxQueuedRunsPerSession must be positive." }
        require(maxQueuedRunsGlobal > 0) { "maxQueuedRunsGlobal must be positive." }
        sessionRunSchedulerConfig = SessionRunSchedulerConfig(
            maxActiveSessions = maxActiveSessions,
            maxQueuedRunsPerSession = maxQueuedRunsPerSession,
            maxQueuedRunsGlobal = maxQueuedRunsGlobal,
        )
    }

    /** Sets recoverable model retry and fallback behavior. */
    internal fun modelRetry(
        maxAttempts: Int = DEFAULT_MODEL_RETRY_MAX_ATTEMPTS,
        initialBackoffMillis: Long = 250L,
        maxBackoffMillis: Long = 2_000L,
        fallbackChain: List<ModelRef> = emptyList(),
    ): AgentRuntimeBuilder = apply {
        modelRetryConfig = ModelRetryConfig(
            maxAttempts = maxAttempts,
            initialBackoffMillis = initialBackoffMillis,
            maxBackoffMillis = maxBackoffMillis,
            fallbackChain = fallbackChain,
        )
    }

    /**
     * Controls host-level confirmation for `web_fetch`. `ALLOW_ALL_HOSTS` skips the per-host
     * confirmation gate entirely (URL validation and private-address denial still apply).
     */
    internal fun networkConfirmationPolicy(policy: NetworkToolConfirmationPolicy): AgentRuntimeBuilder = apply {
        networkConfirmationPolicy = policy
    }

    /**
     * When false, the native `web_fetch` tool is omitted from the model toolset. Hosts that
     * expose a model-visible `web_search` server tool should set this false to avoid the model
     * preferring `web_fetch` over `web_search`.
     */
    internal fun nativeWebFetchEnabled(enabled: Boolean): AgentRuntimeBuilder = apply {
        nativeWebFetchEnabled = enabled
    }

    /**
     * Excludes optional native tools from model requests and direct/nested dispatch.
     * Copies the set; unknown names and protocol-required finish are rejected.
     * An engine is still required for exec_js.
     */
    internal fun disabledNativeTools(names: Set<String>): AgentRuntimeBuilder = apply {
        disabledNativeTools = cc.noharry.agent.kernel.core.tools.snapshotDisabledNativeTools(names)
    }

    /** Registers a host-provided exec engine. */
    fun execEngine(engine: ExecEngine): AgentRuntimeBuilder = apply {
        declarations.execEngine(engine)
    }

    /** Adds JSON policy config text. Build fails fast when config is invalid. */
    fun policyConfigJson(json: String): AgentRuntimeBuilder = apply {
        policyConfigJsons += json
    }

    /** Adds a JSON policy config file. Build fails fast when config is invalid. */
    fun policyConfig(file: File): AgentRuntimeBuilder = apply {
        policyConfigFiles += file
    }

    /** Adds a JSON policy config from the configured virtual workspace. */
    fun policyConfigPath(path: String): AgentRuntimeBuilder = apply {
        policyConfigPaths += normalizedPolicyConfigPath(path)
    }

    internal fun traceVisibility(config: TraceVisibilityConfig): AgentRuntimeBuilder = apply {
        traceVisibilityConfig = config
    }

    /**
     * How the run's public events, summaries and failure reports hide personal data: [DefaultTraceRedactor] unless set;
     * the agent's answers and questions to the user go out as written, for the host to filter if it wants. A
     * [StandardTraceRedactor][cc.noharry.agent.runtime.StandardTraceRedactor] keeps phone numbers or coordinates
     * in events and summaries where an app needs them shown. Secrets are hidden after [redactor] whatever it does.
     */
    fun traceRedactor(redactor: TraceRedactor): AgentRuntimeBuilder = apply {
        traceRedactor = TraceRedactor { value -> SECRETS_ONLY.redact(redactor.redact(value)) }
    }

    /**
     * Same-module storage root only. Must not appear on the public host API surface.
     * Prefer [runtimeEvidence] for host/debug evidence wiring.
     */
    internal fun reliabilityStorageRoot(root: File): AgentRuntimeBuilder = apply {
        // Only apply when experimental evidence config is not already set.
        if (evidenceConfig == null) {
            reliabilityStorageRoot = root
        }
    }

    /**
     * Experimental aggregated host evidence configuration (debug/local only).
     *
     * Single public entry for reliability root, allowlisted probe pack ids, and
     * case binding metadata. Unknown pack ids and illegal case/hash combinations
     * throw [IllegalArgumentException] at configuration time.
     *
     * Does **not** accept internal [ProbePack] instances (no ProbePack in public/JVM ABI).
     */
    @ExperimentalAgentRuntimeApi
    fun runtimeEvidence(config: RuntimeEvidenceConfig): AgentRuntimeBuilder = apply {
        val validated = validateRuntimeEvidenceConfig(config)
        evidenceConfig = validated
        // Storage root is always applied so reliability/session files can share the path;
        // packs resolved only at build time from allowlisted string ids (no ProbePack in ABI).
        reliabilityStorageRoot = validated.storageRoot
    }

    internal fun reliabilityRetentionPolicy(policy: ReliabilityRetentionPolicy): AgentRuntimeBuilder = apply {
        reliabilityRetentionPolicy = policy
    }


    /**
     * Builds the runtime synchronously; call from a worker thread when storage or files are configured. With [storage]
     * the first build on a root in a process opens its database and imports a 0.5 runtime's conversations there, which
     * can take seconds: on Android's main thread that build throws [IllegalStateException]; use [buildAsync].
     */
    fun build(): cc.noharry.agent.AgentRuntime = build(requireModel = true)

    /**
     * Builds a model-free store and recording runtime synchronously, for reads, [AgentThread.record], facts, usage,
     * and blobs without configuring a model. Model-backed turns fail closed when no model is configured. Call from a
     * worker thread when storage is configured, or use [buildStoreAsync].
     */
    @ExperimentalAgentRuntimeApi
    fun buildStore(): cc.noharry.agent.AgentRuntime = build(requireModel = false)

    private fun build(requireModel: Boolean): cc.noharry.agent.AgentRuntime {
        val closeables = registeredCloseables.toList()
        var logs: cc.noharry.agent.runtime.log.RuntimeLogs? = null
        var engine: DefaultAgentRuntime? = null
        var runtime: cc.noharry.agent.runtime.thread.DefaultThreadRuntime? = null
        try {
            val model = configuredModel
            require(!requireModel || model != null) { "Configure a model with model(...) before building a runtime." }
            check(threadStorageRoot != null || inMemoryStorage) { STORAGE_REQUIRED }
            val openedLogs = openRuntimeLogs()
            logs = openedLogs
            val coordination = cc.noharry.agent.runtime.thread.ThreadCoordination.forStore(openedLogs.logs)
            val builtEngine = buildEngine() as DefaultAgentRuntime
            engine = builtEngine
            val builtRuntime = cc.noharry.agent.runtime.thread.DefaultThreadRuntime(
                builtEngine, coordination, loopBudget.imageInputEnabled,
                confirmationTemplate?.expiresInMillis ?: DEFAULT_CONFIRMATION_TIMEOUT_MILLIS,
                nowEpochMillis, { selected -> model?.supportsImageInput(selected) ?: false }, sessionRunSchedulerConfig, openedLogs,
                cc.noharry.agent.runtime.thread.MEMORY_THREADS * historyLimit.toLong(), traceRedactor, historyLimit,
                closeables,
            )
            runtime = builtRuntime
            attachSubagents(builtRuntime)
            return builtRuntime
        } catch (failure: Throwable) {
            if (runtime != null) {
                runCatching { runtime.close() }
            } else {
                engine?.let { runCatching { it.close() } }
                logs?.let { runCatching { it.close() } }
                closeables.forEach { runCatching { it.close() } }
            }
            throw failure
        }
    }

    private fun openRuntimeLogs(): cc.noharry.agent.runtime.log.RuntimeLogs {
        val driver = logStorageDriver()
        threadStorageRoot?.let { root ->
            check(!driver.onMainThread() || cc.noharry.agent.runtime.log.ThreadLogs.isRootOpened(root)) { MAIN_THREAD_BUILD }
        }
        // 0.5 kept each thread's todo list in files under the workspace root; its log keeps it now (P8).
        // Only clean workspace memory/todo when genuine pre-0.6 SDK files exist in the storage root (V1 / R6).
        val todoTargets = listOfNotNull(workspaceRoot?.let { ws ->
            cc.noharry.agent.runtime.log.LegacyDataCleanup.Target(
                File(File(ws, MEMORY_WORKSPACE_DIR), "todo"),
                ws,
                requireSdkSignature = true,
            )
        })
        return if (threadStorageRoot == null && subagents != null) {
            checkNotNull(subagents).memoryRuntimeLogs(secretSources.toList(), hostProjections.toList())
        } else cc.noharry.agent.runtime.log.RuntimeLogs.open(
            threadStorageRoot, driver, todoTargets + legacyCleanupTargets, secretSources.toList(), logSettings,
            hostProjections.toList(),
        )
    }

    private fun attachSubagents(runtime: cc.noharry.agent.runtime.thread.DefaultThreadRuntime) {
        try { subagents?.attach(runtime) } catch (failure: Throwable) { runtime.close(); throw failure }
    }

    internal fun buildEngine(): EngineRuntime {
        val compiled = RuntimeProfileAdapter.compile(
            profile = profile ?: AgentProfile(RuntimeCompositionMessages.DEFAULT_PROFILE_ID),
            declarations = declarations.snapshot(),
            packagedPlugins = plugins.toList(),
            providerTrustLevels = providerTrustLevels.toMap(),
        )
        return try {
            val capabilities = RuntimeProfileAdapter.resolve(compiled)
            val infrastructure = buildRuntimeInfrastructure(capabilities, compiled)
            createRuntime(capabilities, infrastructure, compiled)
        } catch (failure: Throwable) {
            compiled.close()
            throw failure
        }
    }

    /** Builds without configuration or storage I/O on the caller context. */
    suspend fun buildAsync(): cc.noharry.agent.AgentRuntime = buildOffCaller { build() }

    /**
     * Builds a model-free store and recording runtime off the caller context, for reads, [AgentThread.record], facts,
     * usage, and blobs without configuring a model.
     */
    @ExperimentalAgentRuntimeApi
    suspend fun buildStoreAsync(): cc.noharry.agent.AgentRuntime = buildOffCaller { buildStore() }

    private suspend fun buildOffCaller(
        create: () -> cc.noharry.agent.AgentRuntime,
    ): cc.noharry.agent.AgentRuntime {
        val constructed = java.util.concurrent.atomic.AtomicReference<cc.noharry.agent.AgentRuntime?>()
        return try {
            withContext(Dispatchers.IO) {
                create().also { constructed.set(it) }
            }
        } catch (failure: Throwable) {
            constructed.getAndSet(null)?.let { leaked ->
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    runCatching { leaked.closeAndJoin() }
                }
            }
            throw failure
        }
    }

    internal fun registerWorkspace(ref: RuntimeWorkspaceRef, makeDefault: Boolean) {
        runtimeWorkspaces[ref.workspaceId] = ref
        if (makeDefault) defaultWorkspaceId = ref.workspaceId
    }


}

internal data class PendingRuntimeHookRegistration(
    val hook: RuntimeHook,
    val matcher: ToolMatcher,
    val timeoutMillis: Long?,
    val failurePolicy: HookFailurePolicy,
    val registrationId: String? = null,
) {
    fun toRegistration(defaultTimeoutMillis: Long, defaultId: String): RuntimeHookRegistration =
        RuntimeHookRegistration(
            hook = hook,
            matcher = matcher,
            timeoutMillis = timeoutMillis ?: defaultTimeoutMillis,
            failurePolicy = failurePolicy,
            registrationId = registrationId?.takeIf { it.isNotBlank() } ?: defaultId,
        )
}

private fun normalizedPolicyConfigPath(path: String): String =
    VfsPathResolver.normalize(path)?.value
        ?: throw PolicyConfigException("Policy config path must be an absolute VFS path.")

internal const val MEMORY_WORKSPACE_DIR = "memory"
internal const val MAX_POLICY_CONFIG_BYTES = 128 * 1024
internal const val DEFAULT_WORKSPACE_ID = "default"

/** Recent conversation kept verbatim when the session is compacted, as a fraction of the window (dsh: 0.16). */
internal const val CONVERSATION_RETAIN_RATIO = 0.16

/** Why [AgentRuntimeBuilder.build] refused to build without explicit [AgentRuntimeBuilder.storage] or [AgentRuntimeBuilder.inMemory]. */
internal const val STORAGE_REQUIRED =
    "Configure storage(dir) for persistent conversations (requires cc.noharry:agent-runtime-android on Android or " +
        "org.xerial:sqlite-jdbc on the JVM), or call inMemory() to explicitly opt into in-memory storage (up to 16 idle threads, LRU eviction)."

/** Why [AgentRuntimeBuilder.build] refused to run on Android's main thread. */
internal const val MAIN_THREAD_BUILD =
    "build() with storage(dir) opens the SQLite conversation store and performs initial cleanup on disk: " +
        "on the main thread use buildAsync(), or call build() from a worker thread, the first time in a process."

/** What a host's redactor is always followed by: secrets hidden, nothing else changed. */
internal val SECRETS_ONLY = StandardTraceRedactor(phones = false, locations = false)
