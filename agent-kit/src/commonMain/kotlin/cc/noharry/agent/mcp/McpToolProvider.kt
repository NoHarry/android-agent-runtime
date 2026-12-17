package cc.noharry.agent.mcp

import cc.noharry.agent.mcp.interaction.McpInteractionHandler
import cc.noharry.agent.mcp.interaction.McpMrtrElicitationCoordinator
import cc.noharry.agent.mcp.interaction.McpMrtrExecutionResult
import cc.noharry.agent.mcp.interaction.McpMrtrTerminalState
import cc.noharry.agent.mcp.tasks.McpTaskDescriptor
import cc.noharry.agent.mcp.tasks.McpTaskState
import cc.noharry.agent.mcp.tasks.McpTaskStatus
import cc.noharry.agent.mcp.tasks.McpTaskStore
import cc.noharry.agent.kit.internal.KitClock
import cc.noharry.agent.kit.internal.KitReentrantLock
import cc.noharry.agent.kit.internal.withLock
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolExecutionPolicyResolver
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolInitializeResult
import cc.noharry.agent.spi.ToolPromptDescriptor
import cc.noharry.agent.spi.ToolResourceDescriptor
import cc.noharry.agent.spi.mcp.McpClientProvider
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** Propagates through delegating and descriptor-enriching providers without changing the provider SPI. */
internal object FreshToolListing : CoroutineContext.Element, CoroutineContext.Key<FreshToolListing> {
    override val key: CoroutineContext.Key<*> get() = this
}

/**
 * Keeps an MCP server's tool list between runs, so a run need not wait on `tools/list`: [get] returns the kept list or
 * loads it with `fetch`. Implementations may override [invalidate] to react to `notifications/tools/list_changed`.
 */
fun interface McpToolCatalog {
    suspend fun get(fetch: suspend () -> List<ToolDescriptor>): List<ToolDescriptor>
}

/** Optional [McpToolCatalog] extension supporting generation-based invalidation on `list_changed`. */
interface InvalidatableMcpToolCatalog : McpToolCatalog {
    fun invalidate()
}

/**
 * Multiplatform MCP tool, resource, and prompt provider over any [McpClient] (or legacy [McpRpcClient]).
 *
 * - Maps MCP `image` content blocks (`image/png`, `image/jpeg`, `image/webp`, <= 4 MiB) to [ToolCallResult.images]
 *   with SHA-256 digests and strips raw Base64 from `resultJson`.
 * - Preserves `resource_link` content blocks and arbitrary JSON (`JsonElement`) `structuredContent`.
 * - Never treats MRTR `InputRequired`, `TaskAccepted`, or non-idempotent `UnknownOutcome` as completed success or
 *   blindly retryable.
 * - Exposes full `resources/list`, `resources/read`, `resources/templates/list`, `prompts/list`, and `prompts/get`.
 * - Propagates server `list_changed` notifications into catalog caches.
 */
@OptIn(ExperimentalAgentRuntimeApi::class)
class McpToolProvider(
    private val client: McpClient,
    override val serverId: String,
    override val displayName: String = serverId,
    private val catalog: McpToolCatalog? = null,
    private val describe: (ToolDescriptor) -> ToolDescriptor = { it },
    private val resourceCatalog: McpResourceCatalog? = null,
    private val promptCatalog: McpPromptCatalog? = null,
    private val trustLevel: ToolExecutionTrustLevel = ToolExecutionTrustLevel.UNTRUSTED_MCP,
    private val interactionHandler: McpInteractionHandler? = null,
    private val taskStore: McpTaskStore? = null,
    private val messages: McpClientMessages = McpClientMessages.Default,
    private val maxListPages: Int = DEFAULT_MAX_LIST_PAGES,
    private val maxInteractionRounds: Int = DEFAULT_MAX_INTERACTION_ROUNDS,
    private val nowMillis: () -> Long = { KitClock.currentTimeMillis() },
) : McpClientProvider, AutoCloseable {
    /** Backwards-compatible constructor accepting [McpRpcClient] (automatically unwrapping [McpHttpClient]). */
    constructor(
        client: McpRpcClient,
        serverId: String,
        displayName: String = serverId,
        catalog: McpToolCatalog? = null,
        describe: (ToolDescriptor) -> ToolDescriptor = { it },
        resourceCatalog: McpResourceCatalog? = null,
        promptCatalog: McpPromptCatalog? = null,
        trustLevel: ToolExecutionTrustLevel = ToolExecutionTrustLevel.UNTRUSTED_MCP,
        interactionHandler: McpInteractionHandler? = null,
        taskStore: McpTaskStore? = null,
        messages: McpClientMessages = McpClientMessages.Default,
        maxListPages: Int = DEFAULT_MAX_LIST_PAGES,
        maxInteractionRounds: Int = DEFAULT_MAX_INTERACTION_ROUNDS,
        nowMillis: () -> Long = { KitClock.currentTimeMillis() },
    ) : this(
        client = unwrapClient(client),
        serverId = serverId,
        displayName = displayName,
        catalog = catalog,
        describe = describe,
        resourceCatalog = resourceCatalog,
        promptCatalog = promptCatalog,
        trustLevel = trustLevel,
        interactionHandler = interactionHandler,
        taskStore = taskStore,
        messages = messages,
        maxListPages = maxListPages,
        maxInteractionRounds = maxInteractionRounds,
        nowMillis = nowMillis,
    )

    private val descriptorsLock = KitReentrantLock()
    private val knownDescriptors = mutableMapOf<String, ToolDescriptor>()
    private val closeLock = KitReentrantLock()
    private var unsubscribeNotifications: (() -> Unit)? = null

    init {
        unsubscribeNotifications = client.addNotificationListener(::onServerNotification)
    }

    /** Detaches this provider's notification listener from the shared [client] without closing [client]. */
    override fun close() {
        val unsubscribe = closeLock.withLock {
            val handle = unsubscribeNotifications
            unsubscribeNotifications = null
            handle
        }
        unsubscribe?.invoke()
    }

    override val providerConcurrency: ProviderConcurrencyDeclaration =
        if (client is StreamableMcpClient) {
            ProviderConcurrencyDeclaration.threadSafe()
        } else {
            ProviderConcurrencyDeclaration.serialized()
        }

    override suspend fun initialize(context: ToolInitializeContext): ToolInitializeResult {
        val result = client.connect()
        return if (result.ok) {
            ToolInitializeResult.connected("$displayName connected.")
        } else {
            ToolInitializeResult.failed(result.errorMessage ?: "$displayName connection failed.")
        }
    }

    override suspend fun listTools(): List<ToolDescriptor> {
        val rawTools = if (coroutineContext[FreshToolListing] != null) {
            (catalog as? InvalidatableMcpToolCatalog)?.invalidate()
            listMcpToolsOrThrow(client, messages, maxListPages)
        } else {
            catalog?.get { listMcpToolsOrThrow(client, messages, maxListPages) }
                ?: listMcpToolsOrThrow(client, messages, maxListPages)
        }
        val described = rawTools.map(describe)
        descriptorsLock.withLock {
            knownDescriptors.clear()
            described.forEach { knownDescriptors[it.name] = it }
        }
        return described
    }

    override suspend fun listResources(): List<ToolResourceDescriptor> =
        listResourceDescriptors().map(McpResourceDescriptor::toToolResourceDescriptor)

    /** Lists all MCP resources across pages using [resourceCatalog] when configured. */
    suspend fun listResourceDescriptors(scopeKey: String = McpCatalogCache.DEFAULT_SCOPE_KEY): List<McpResourceDescriptor> {
        val result = resourceCatalog?.getResources(scopeKey) {
            listMcpResources(client, messages, maxListPages)
        } ?: listMcpResources(client, messages, maxListPages)
        return unwrapListing(McpMethods.RESOURCES_LIST, result)
    }

    /** Reads a resource by [uri] via `resources/read`. */
    suspend fun readResource(uri: String): McpResourceReadResult {
        val outcome = client.readResource(uri)
        val resultObj = requireCompleteObject(McpMethods.RESOURCES_READ, outcome)
        return parseResourceReadResult(resultObj)
    }

    /** Lists all MCP resource templates across pages using [resourceCatalog] when configured. */
    suspend fun listResourceTemplates(
        scopeKey: String = McpCatalogCache.DEFAULT_SCOPE_KEY,
    ): List<McpResourceTemplateDescriptor> {
        val result = resourceCatalog?.getResourceTemplates(scopeKey) {
            listMcpResourceTemplates(client, messages, maxListPages)
        } ?: listMcpResourceTemplates(client, messages, maxListPages)
        return unwrapListing(McpMethods.RESOURCES_TEMPLATES_LIST, result)
    }

    override suspend fun listPrompts(): List<ToolPromptDescriptor> =
        listPromptDescriptors().map(McpPromptDescriptor::toToolPromptDescriptor)

    /** Lists all MCP prompts across pages using [promptCatalog] when configured. */
    suspend fun listPromptDescriptors(scopeKey: String = McpCatalogCache.DEFAULT_SCOPE_KEY): List<McpPromptDescriptor> {
        val result = promptCatalog?.getPrompts(scopeKey) {
            listMcpPrompts(client, messages, maxListPages)
        } ?: listMcpPrompts(client, messages, maxListPages)
        return unwrapListing(McpMethods.PROMPTS_LIST, result)
    }

    /** Fetches a prompt by [name] and [arguments] via `prompts/get`. */
    suspend fun getPrompt(name: String, arguments: Map<String, String> = emptyMap()): McpPromptGetResult {
        val outcome = client.getPrompt(name, arguments)
        val resultObj = requireCompleteObject(McpMethods.PROMPTS_GET, outcome)
        return parsePromptGetResult(resultObj, serverId = serverId, promptName = name)
    }

    override suspend fun callTool(
        toolName: String,
        argumentsJson: String,
        context: ToolCallContext,
    ): ToolCallResult {
        val arguments = parseJsonObjectOrNull(argumentsJson) ?: return ToolCallResult(
            success = false,
            resultJson = errorJson(INVALID_ARGUMENTS_CODE, "Tool arguments must be a JSON object.", toolName),
        )
        val idempotent = isToolCallIdempotent(toolName)
        val callParams = buildToolsCallParams(toolName, arguments)
        val handler = interactionHandler
        if (handler == null) {
            val outcome = client.call(McpMethods.TOOLS_CALL, callParams, McpCallOptions(idempotent = idempotent))
            return mapCallOutcome(toolName, idempotent, outcome)
        }
        return executeWithMrtrCoordinator(toolName, callParams, idempotent, handler)
    }

    private suspend fun executeWithMrtrCoordinator(
        toolName: String,
        callParams: JsonObject,
        idempotent: Boolean,
        handler: McpInteractionHandler,
    ): ToolCallResult {
        val coordinator = McpMrtrElicitationCoordinator(
            interactionHandler = handler,
            maxRounds = maxInteractionRounds,
        )
        val bridge = MrtrCallBridge()
        var localIdSeq = 0
        val mrtrResult = coordinator.execute(
            method = McpMethods.TOOLS_CALL,
            initialParams = callParams,
            nextRequestId = { JsonPrimitive(++localIdSeq) },
            sendRequest = { envelope -> sendMrtrRound(envelope, idempotent, bridge) },
        )
        bridge.shortCircuitOutcome?.let { return mapCallOutcome(toolName, idempotent, it) }
        return mapMrtrResult(toolName, idempotent, mrtrResult, bridge)
    }

    private suspend fun sendMrtrRound(
        rpcEnvelope: JsonObject,
        idempotent: Boolean,
        bridge: MrtrCallBridge,
    ): JsonObject {
        val localId = rpcEnvelope["id"] ?: JsonPrimitive(0)
        val reqParams = (rpcEnvelope["params"] as? JsonObject) ?: EMPTY_PARAMS
        val options = McpCallOptions(
            idempotent = idempotent,
            requestState = reqParams["requestState"],
            inputResponses = (reqParams["inputResponses"] as? JsonObject)
                ?.entries
                ?.mapNotNull { (k, v) -> (v as? JsonObject)?.let { k to it } }
                ?.toMap(),
        )
        return when (val outcome = client.call(McpMethods.TOOLS_CALL, reqParams, options)) {
            is McpCallOutcome.Complete -> {
                bridge.lastComplete = outcome
                bridge.lastRpcFailure = null
                buildJsonObject { put("jsonrpc", "2.0"); put("id", localId); put("result", outcome.result) }
            }
            is McpCallOutcome.InputRequired -> {
                bridge.lastInputRequired = outcome
                buildJsonObject { put("jsonrpc", "2.0"); put("id", localId); put("result", outcome.raw) }
            }
            is McpCallOutcome.RpcFailure -> {
                bridge.lastRpcFailure = outcome
                rpcErrorEnvelope(localId, outcome.code, outcome.message, outcome.data)
            }
            is McpCallOutcome.TaskAccepted,
            is McpCallOutcome.TransportFailure,
            is McpCallOutcome.UnknownOutcome,
            -> {
                bridge.shortCircuitOutcome = outcome
                rpcErrorEnvelope(localId, -1, "short-circuit", null)
            }
        }
    }

    private fun rpcErrorEnvelope(
        localId: JsonElement,
        code: Int,
        message: String,
        data: JsonElement?,
    ): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", localId)
        put(
            "error",
            buildJsonObject {
                put("code", code)
                put("message", message)
                data?.let { put("data", it) }
            },
        )
    }

    private suspend fun mapMrtrResult(
        toolName: String,
        idempotent: Boolean,
        result: McpMrtrExecutionResult,
        bridge: MrtrCallBridge,
    ): ToolCallResult = when (result.state) {
        McpMrtrTerminalState.COMPLETED -> {
            val complete = bridge.lastComplete ?: McpCallOutcome.Complete(result.finalResult ?: EMPTY_PARAMS)
            mapCallOutcome(toolName, idempotent, complete)
        }
        McpMrtrTerminalState.MAX_ROUNDS_EXCEEDED -> bridge.lastInputRequired
            ?.let { mapCallOutcome(toolName, idempotent, it) }
            ?: ToolCallResult(false, errorJson(MCP_INPUT_REQUIRED_CODE, result.errorMessage ?: "Max elicitation rounds exceeded.", toolName))
        McpMrtrTerminalState.DECLINED -> ToolCallResult(
            success = false,
            resultJson = errorJson(MCP_INPUT_DECLINED_CODE, result.errorMessage ?: "User declined elicitation.", toolName),
            retryable = false,
        )
        McpMrtrTerminalState.CANCELLED -> ToolCallResult(
            success = false,
            resultJson = errorJson(MCP_INPUT_CANCELLED_CODE, result.errorMessage ?: "User cancelled elicitation.", toolName),
            retryable = false,
        )
        McpMrtrTerminalState.FAILED -> {
            val rpcFailure = bridge.lastRpcFailure
            if (rpcFailure != null && result.validationErrors.isEmpty()) {
                mapCallOutcome(toolName, idempotent, rpcFailure)
            } else {
                ToolCallResult(
                    success = false,
                    resultJson = errorJson(MCP_ELICITATION_FAILED_CODE, result.errorMessage ?: "Elicitation failed.", toolName),
                    retryable = false,
                )
            }
        }
    }

    private class MrtrCallBridge {
        var lastComplete: McpCallOutcome.Complete? = null
        var lastInputRequired: McpCallOutcome.InputRequired? = null
        var lastRpcFailure: McpCallOutcome.RpcFailure? = null
        var shortCircuitOutcome: McpCallOutcome? = null
    }

    private suspend fun mapCallOutcome(
        toolName: String,
        idempotent: Boolean,
        outcome: McpCallOutcome,
    ): ToolCallResult = when (outcome) {
        is McpCallOutcome.Complete -> {
            val parsed = parseMcpToolCallOutput(outcome.result, outcome.meta, serverId, toolName)
            ToolCallResult(
                success = !parsed.isError,
                resultJson = parsed.sanitizedResultJson,
                retryable = false,
                images = parsed.images,
            )
        }
        is McpCallOutcome.InputRequired -> ToolCallResult(
            success = false,
            resultJson = inputRequiredJson(toolName, outcome),
            retryable = false,
        )
        is McpCallOutcome.TaskAccepted -> {
            recordAcceptedTask(outcome)
            ToolCallResult(
                success = false,
                resultJson = taskAcceptedJson(toolName, outcome),
                retryable = false,
            )
        }
        is McpCallOutcome.RpcFailure -> ToolCallResult(
            success = false,
            resultJson = rpcFailureJson(toolName, outcome),
            retryable = false,
        )
        is McpCallOutcome.TransportFailure -> ToolCallResult(
            success = false,
            resultJson = errorJson(MCP_TRANSPORT_CODE, outcome.message, toolName),
            retryable = outcome.retryable && idempotent,
        )
        is McpCallOutcome.UnknownOutcome -> ToolCallResult(
            success = false,
            resultJson = errorJson(MCP_UNKNOWN_OUTCOME_CODE, outcome.message, toolName),
            retryable = false,
            commitStatus = RuntimeCommitStatus.UNKNOWN,
        )
    }

    private suspend fun recordAcceptedTask(accepted: McpCallOutcome.TaskAccepted) {
        val store = taskStore ?: return
        val now = nowMillis()
        val descriptor = McpTaskDescriptor(
            taskId = accepted.taskId,
            serverId = serverId,
            status = McpTaskStatus.fromWire(accepted.status),
            createdAtMillis = now,
            lastUpdatedAtMillis = now,
            pollIntervalMillis = accepted.pollAfterMs,
            raw = accepted.raw,
        )
        store.save(McpTaskState.Active(descriptor))
    }

    private fun isToolCallIdempotent(toolName: String): Boolean {
        val descriptor = descriptorsLock.withLock { knownDescriptors[toolName] } ?: return false
        return ToolExecutionPolicyResolver.resolve(descriptor, trustLevel).retryableOnTransportLoss
    }

    private fun onServerNotification(notification: McpServerNotification) {
        if (notification !is McpServerNotification.ListChanged) return
        when (notification.kind) {
            McpListChangedKind.TOOLS -> (catalog as? InvalidatableMcpToolCatalog)?.invalidate()
            McpListChangedKind.RESOURCES -> resourceCatalog?.invalidate()
            McpListChangedKind.PROMPTS -> promptCatalog?.invalidate()
        }
    }

    private fun <T> unwrapListing(method: String, result: McpListingResult<T>): List<T> = when (result) {
        is McpListingResult.Success -> result.items
        is McpListingResult.Failure -> throw McpListingException(method, result.problem, result.cause)
    }

    private fun requireCompleteObject(method: String, outcome: McpCallOutcome): JsonObject = when (outcome) {
        is McpCallOutcome.Complete -> outcome.result as? JsonObject
            ?: throw McpListingException(method, messages.listingFailed(method, "Result was not a JSON object."))
        is McpCallOutcome.RpcFailure -> throw McpListingException(method, messages.listingFailed(method, outcome.message))
        is McpCallOutcome.TransportFailure -> throw McpListingException(method, messages.listingFailed(method, outcome.message))
        is McpCallOutcome.UnknownOutcome -> throw McpListingException(method, messages.listingFailed(method, outcome.message))
        is McpCallOutcome.InputRequired -> throw McpListingException(method, messages.listingFailed(method, "Server requested input."))
        is McpCallOutcome.TaskAccepted -> throw McpListingException(method, messages.listingFailed(method, "Server returned async task ${outcome.taskId}."))
    }
}

/** Every page of `tools/list`; empty when any page failed (backwards-compatible helper). */
suspend fun listMcpToolsCatalog(client: McpRpcClient): List<ToolDescriptor> =
    listMcpTools(client).let { if (it.problem == null) it.tools else emptyList() }

/** A server's whole tool list, or why it could not be read. */
class McpToolsListing(val tools: List<ToolDescriptor>, val problem: String? = null)

/** Reads every page of the server's `tools/list` through an [McpRpcClient]; [messages] words a problem. */
suspend fun listMcpTools(
    client: McpRpcClient,
    messages: McpClientMessages = McpClientMessages.Default,
    maxPages: Int = DEFAULT_MAX_LIST_PAGES,
): McpToolsListing = listMcpTools(unwrapClient(client), messages, maxPages)

/** Reads every page of the server's `tools/list` through an [McpClient]; [messages] words a problem. */
suspend fun listMcpTools(
    client: McpClient,
    messages: McpClientMessages = McpClientMessages.Default,
    maxPages: Int = DEFAULT_MAX_LIST_PAGES,
    interactive: Boolean = true,
): McpToolsListing = when (
    val result = listPaginated(
        client = client,
        method = McpMethods.TOOLS_LIST,
        itemsField = "tools",
        parseItem = ::parseToolDescriptor,
        messages = messages,
        maxPages = maxPages,
        interactive = interactive,
    )
) {
    is McpListingResult.Success -> McpToolsListing(result.items)
    is McpListingResult.Failure -> McpToolsListing(emptyList(), result.problem)
}

/** Strict `tools/list` that throws [McpListingException] on any transport, RPC, cursor-cycle, or over-page error. */
suspend fun listMcpToolsOrThrow(
    client: McpClient,
    messages: McpClientMessages = McpClientMessages.Default,
    maxPages: Int = DEFAULT_MAX_LIST_PAGES,
    interactive: Boolean = true,
): List<ToolDescriptor> {
    val listing = listMcpTools(client, messages, maxPages, interactive)
    listing.problem?.let { throw McpListingException(McpMethods.TOOLS_LIST, it) }
    return listing.tools
}

/** Strict paginated `resources/list` (never returns truncated over-page results). */
suspend fun listMcpResources(
    client: McpClient,
    messages: McpClientMessages = McpClientMessages.Default,
    maxPages: Int = DEFAULT_MAX_LIST_PAGES,
    interactive: Boolean = true,
): McpListingResult<McpResourceDescriptor> = listPaginated(
    client = client,
    method = McpMethods.RESOURCES_LIST,
    itemsField = "resources",
    parseItem = ::parseResourceDescriptor,
    messages = messages,
    maxPages = maxPages,
    interactive = interactive,
)

/** Strict paginated `resources/templates/list` (never returns truncated over-page results). */
suspend fun listMcpResourceTemplates(
    client: McpClient,
    messages: McpClientMessages = McpClientMessages.Default,
    maxPages: Int = DEFAULT_MAX_LIST_PAGES,
    interactive: Boolean = true,
): McpListingResult<McpResourceTemplateDescriptor> = listPaginated(
    client = client,
    method = McpMethods.RESOURCES_TEMPLATES_LIST,
    itemsField = "resourceTemplates",
    parseItem = ::parseResourceTemplateDescriptor,
    messages = messages,
    maxPages = maxPages,
    interactive = interactive,
)

/** Strict paginated `prompts/list` (never returns truncated over-page results). */
suspend fun listMcpPrompts(
    client: McpClient,
    messages: McpClientMessages = McpClientMessages.Default,
    maxPages: Int = DEFAULT_MAX_LIST_PAGES,
    interactive: Boolean = true,
): McpListingResult<McpPromptDescriptor> = listPaginated(
    client = client,
    method = McpMethods.PROMPTS_LIST,
    itemsField = "prompts",
    parseItem = ::parsePromptDescriptor,
    messages = messages,
    maxPages = maxPages,
    interactive = interactive,
)

private suspend fun <T> listPaginated(
    client: McpClient,
    method: String,
    itemsField: String,
    parseItem: (JsonElement) -> T?,
    messages: McpClientMessages,
    maxPages: Int,
    interactive: Boolean,
): McpListingResult<T> {
    require(maxPages > 0) { "maxPages must be positive: $maxPages" }
    val collected = mutableListOf<T>()
    var cursor: String? = null
    val seenCursors = mutableSetOf<String>()
    repeat(maxPages) {
        val params = if (cursor == null) EMPTY_PARAMS else buildJsonObject { put(CURSOR_PARAM, JsonPrimitive(cursor)) }
        val outcome = client.call(method, params, McpCallOptions(idempotent = true, interactive = interactive))
        val page = extractListPage(method, itemsField, parseItem, outcome, messages)
        if (page.problem != null) return McpListingResult.Failure(page.problem)
        collected += page.items
        val nextCursor = page.nextCursor ?: return McpListingResult.Success(collected)
        if (!seenCursors.add(nextCursor)) {
            return McpListingResult.Failure(cursorRepeatedMessage(method, messages))
        }
        cursor = nextCursor
    }
    return McpListingResult.Failure(tooManyPagesMessage(method, maxPages, messages))
}

private data class ListPage<T>(
    val items: List<T> = emptyList(),
    val nextCursor: String? = null,
    val problem: String? = null,
)

private fun <T> extractListPage(
    method: String,
    itemsField: String,
    parseItem: (JsonElement) -> T?,
    outcome: McpCallOutcome,
    messages: McpClientMessages,
): ListPage<T> = when (outcome) {
    is McpCallOutcome.Complete -> {
        val resultObj = outcome.result as? JsonObject
            ?: return ListPage(problem = if (method == McpMethods.TOOLS_LIST) messages.toolsListNotJson() else messages.listingFailed(method, "Not a JSON object"))
        val items = (resultObj[itemsField] as? JsonArray).orEmpty().mapNotNull(parseItem)
        val nextCursor = resultObj[NEXT_CURSOR_FIELD]
            ?.takeUnless { it is JsonNull }
            ?.let { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotEmpty) }
        ListPage(items = items, nextCursor = nextCursor)
    }
    is McpCallOutcome.RpcFailure -> ListPage(
        problem = if (method == McpMethods.TOOLS_LIST) messages.toolsListError(outcome.message) else messages.listingFailed(method, outcome.message),
    )
    is McpCallOutcome.TransportFailure -> ListPage(problem = outcome.message)
    is McpCallOutcome.UnknownOutcome -> ListPage(problem = outcome.message)
    is McpCallOutcome.InputRequired -> ListPage(problem = messages.listingFailed(method, "input_required"))
    is McpCallOutcome.TaskAccepted -> ListPage(problem = messages.listingFailed(method, "task_accepted:${outcome.taskId}"))
}

private fun cursorRepeatedMessage(method: String, messages: McpClientMessages): String =
    if (method == McpMethods.TOOLS_LIST) messages.toolsListCursorRepeated() else messages.listingCursorRepeated(method)

private fun tooManyPagesMessage(method: String, maxPages: Int, messages: McpClientMessages): String =
    if (method == McpMethods.TOOLS_LIST) messages.toolsListTooManyPages(maxPages) else messages.listingTooManyPages(method, maxPages)

private fun unwrapClient(client: McpRpcClient): McpClient =
    if (client is McpHttpClient) client.asMcpClient() else McpRpcClientAdapter(client)

private fun buildToolsCallParams(toolName: String, arguments: JsonObject): JsonObject =
    buildJsonObject {
        put("name", JsonPrimitive(toolName))
        put("arguments", arguments)
    }

private fun inputRequiredJson(toolName: String, outcome: McpCallOutcome.InputRequired): String =
    buildJsonObject {
        put("ok", false)
        put("code", MCP_INPUT_REQUIRED_CODE)
        put("tool", toolName)
        outcome.requestState?.let { put("requestState", it) }
        put("mode", outcome.prompt.mode.name.lowercase())
        put("message", outcome.prompt.message)
        outcome.prompt.url?.let { put("url", it) }
        outcome.prompt.requestedSchema?.let { put("requestedSchema", it) }
        if (outcome.inputRequests.size > 1) {
            put("inputRequestKeys", buildJsonArray { outcome.inputRequests.keys.forEach { add(JsonPrimitive(it)) } })
        }
    }.toString()

private fun taskAcceptedJson(toolName: String, outcome: McpCallOutcome.TaskAccepted): String =
    buildJsonObject {
        put("ok", false)
        put("code", MCP_TASK_ACCEPTED_CODE)
        put("tool", toolName)
        put("taskId", outcome.taskId)
        put("status", outcome.status)
        outcome.pollAfterMs?.let { put("pollAfterMs", it) }
    }.toString()

private fun rpcFailureJson(toolName: String, outcome: McpCallOutcome.RpcFailure): String =
    buildJsonObject {
        put("ok", false)
        put("code", MCP_RPC_ERROR_CODE)
        put("rpcCode", outcome.code)
        put("tool", toolName)
        put("message", outcome.message)
        outcome.data?.let { put("data", it) }
    }.toString()

private fun errorJson(code: String, message: String, toolName: String): String =
    buildJsonObject {
        put("ok", false)
        put("code", code)
        put("tool", toolName)
        put("message", message)
    }.toString()

private const val CURSOR_PARAM = "cursor"
private const val NEXT_CURSOR_FIELD = "nextCursor"
private const val DEFAULT_MAX_LIST_PAGES = 128
private const val DEFAULT_MAX_INTERACTION_ROUNDS = 3
private const val INVALID_ARGUMENTS_CODE = "MCP_INVALID_ARGUMENTS"
internal const val MCP_TRANSPORT_CODE = "MCP_TRANSPORT_ERROR"
private const val MCP_UNKNOWN_OUTCOME_CODE = "MCP_UNKNOWN_OUTCOME"
private const val MCP_INPUT_REQUIRED_CODE = "MCP_INPUT_REQUIRED"
private const val MCP_INPUT_DECLINED_CODE = "MCP_INPUT_DECLINED"
private const val MCP_INPUT_CANCELLED_CODE = "MCP_INPUT_CANCELLED"
private const val MCP_ELICITATION_FAILED_CODE = "MCP_ELICITATION_FAILED"
private const val MCP_TASK_ACCEPTED_CODE = "MCP_TASK_ACCEPTED"
private const val MCP_RPC_ERROR_CODE = "MCP_RPC_ERROR"
private val EMPTY_PARAMS = JsonObject(emptyMap())
