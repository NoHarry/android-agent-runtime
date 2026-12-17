package cc.noharry.agent.androiduse

import android.content.Context
import android.os.SystemClock
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolInitializeResult
import cc.noharry.agent.spi.ToolPrefetchProvider
import cc.noharry.agent.spi.ToolPrefetchRequest
import cc.noharry.agent.spi.ToolPrefetchTrace
import cc.noharry.agent.spi.mcp.McpClientProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put

/**
 * Android Use tools over [AndroidUseAccessibilityService]: `android_observe` and `android_action`.
 *
 * All coordinates share a single canonical logical [AndroidUseViewport] whether or not a screenshot is attached.
 * Both tools accept 3-state `includeScreenshot` (`"auto"` / `"always"` / `"never"`). Internal visual change
 * verification is decoupled from JPEG attachment.
 */
@OptIn(ExperimentalAgentRuntimeApi::class)
class AndroidUseToolProvider internal constructor(
    private val device: AndroidUseDevice,
    private val presenter: AndroidUsePresenter,
    private val options: AndroidUseOptions,
    private val lease: AndroidUseLease,
    private val nowMillis: () -> Long,
) : McpClientProvider, ToolPrefetchProvider {
    /** Builds the provider over this app's accessibility service; the host must have enabled it. */
    constructor(
        context: Context,
        presenter: AndroidUsePresenter = AndroidUsePresenter.None,
        options: AndroidUseOptions = AndroidUseOptions(),
    ) : this(
        AccessibilityAndroidUseDevice(context.applicationContext, options.observeOwnApp),
        presenter,
        options,
        AndroidUseLease.process,
        SystemClock::elapsedRealtime,
    )

    override val serverId: String = ANDROID_USE_SERVER_ID
    override val displayName: String = "Android Use"

    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.serialized()

    private val book = ObservationBook(options.jsonDescriptionActions)
    private val loopDetector = GuiLoopDetector()
    private val runner = AndroidUseActionRunner(device, presenter, options.presenterTimeoutMillis)
    private val announcedRuns = mutableSetOf<String>()

    override suspend fun initialize(context: ToolInitializeContext): ToolInitializeResult =
        if (device.isConnected()) ToolInitializeResult.connected() else ToolInitializeResult.failed(NOT_CONNECTED_MESSAGE)

    override suspend fun listTools(): List<ToolDescriptor> =
        listOf(
            observeToolDescriptor(options.fallbackOnly, options.smartScreenshots),
            actionToolDescriptor(options.fallbackOnly, options.smartScreenshots),
        )

    override val remotePrefetchEnabled: Boolean get() = false

    override fun localToolNames(request: ToolPrefetchRequest): List<String> =
        if (options.preloadTools) listOf(ANDROID_OBSERVE, ANDROID_ACTION) else emptyList()

    override suspend fun prefetchTools(request: ToolPrefetchRequest, trace: ToolPrefetchTrace): List<String> = emptyList()

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        val args = parseArguments(argumentsJson) ?: return failureResult(ARGUMENT_INVALID, "Arguments must be a JSON object.")
        if (!device.isConnected()) return failureResult(SERVICE_NOT_CONNECTED, NOT_CONNECTED_MESSAGE)
        if (!lease.acquire(context.sessionId, context.runId, nowMillis(), options.leaseIdleMillis)) {
            return failureResult(DEVICE_BUSY, "Another task is using the screen. Try again shortly.")
        }
        return try {
            announce(context.runId)
            when (toolName) {
                ANDROID_OBSERVE -> handleObserve(args, context)
                ANDROID_ACTION -> handleAction(args, context)
                else -> failureResult(ARGUMENT_INVALID, "Unknown Android Use tool: $toolName")
            }
        } catch (error: DisplayUnavailableException) {
            failureResult(error.code, error.message)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            failureResult(DEVICE_ERROR, error.message ?: error.javaClass.simpleName)
        } finally {
            lease.touch(context.runId, nowMillis())
        }
    }

    private suspend fun handleObserve(args: JsonObject, context: ToolCallContext): ToolCallResult {
        val mode = parseScreenshotMode(args) ?: return invalidScreenshotMode()
        val displayId = parseDisplayId(args) ?: return invalidDisplayId()
        validateDisplay(displayId)?.let { return it }
        val previous = book.latest(context.runId, displayId)
        val draft = readDraft(displayId)
        val observation = finalizeObservation(context.runId, draft, mode, previous, progressHint = null, existingSig = null)
        loopDetector.recordObserve(context.runId, displayId, observation.fingerprint)
        return successResult(observation)
    }

    private suspend fun handleAction(args: JsonObject, context: ToolCallContext): ToolCallResult {
        val mode = parseScreenshotMode(args) ?: return invalidScreenshotMode()
        val displayId = parseDisplayId(args) ?: return invalidDisplayId()
        validateDisplay(displayId)?.let { return it }
        val action = AndroidUseAction.fromWire(args.string("action"))
            ?: return failureResult(ARGUMENT_INVALID, "Unknown action: ${args.string("action")}")
        val latest = book.latest(context.runId, displayId)
        if (action.requiresObservation() && (latest == null || args.string("observationId") != latest.id)) {
            val fresh = freshStaleObservation(context.runId, displayId, mode, latest)
            return failureResult(STALE_OBSERVATION, "Act on the latest observation. A fresh one is attached.", fresh)
        }
        val outcome = try {
            runner.perform(action, args, latest)
        } catch (_: StaleNodeException) {
            val fresh = freshStaleObservation(context.runId, displayId, mode, latest)
            return failureResult(STALE_OBSERVATION, STALE_NODES_MESSAGE, fresh)
        }
        if (outcome is ActionOutcome.Refused) return failureResult(outcome.code, outcome.message)
        return finishAction(context.runId, displayId, action, outcome as ActionOutcome.Done, latest, mode)
    }

    private suspend fun finishAction(
        runId: String,
        displayId: Int,
        action: AndroidUseAction,
        done: ActionOutcome.Done,
        latest: Observation?,
        mode: ScreenshotMode,
    ): ToolCallResult {
        device.awaitSettled(SETTLE_QUIET_MILLIS, SETTLE_MAX_MILLIS)
        val read = verifyPostAction(latest, action, done, displayId)
        val progressHint = loopDetector.recordAction(runId, displayId, read.draft.fingerprint, read.changed)
        val next = finalizeObservation(runId, read.draft, mode, previous = latest, progressHint = progressHint, existingSig = read.visualSig)
        if (!done.ok) {
            return failureResult(ACTION_FAILED, "The device did not perform ${action.wireName}.", next) {
                progressHint?.let { put("progressHint", it.wireName) }
            }
        }
        return successResult(next) {
            put("action", action.wireName)
            done.target?.let { put("target", it) }
            put("changed", read.changed)
            if (read.visualChange != VisualChange.NOT_CHECKED) put("visualChange", read.visualChange.wireName)
            progressHint?.let { put("progressHint", it.wireName) }
        }
    }

    private suspend fun freshStaleObservation(
        runId: String,
        displayId: Int,
        mode: ScreenshotMode,
        previous: Observation?,
    ): Observation {
        val draft = readDraft(displayId)
        val observation = finalizeObservation(runId, draft, mode, previous, progressHint = null, existingSig = null)
        loopDetector.recordObserve(runId, displayId, observation.fingerprint)
        return observation
    }

    private suspend fun verifyPostAction(
        latest: Observation?,
        action: AndroidUseAction,
        done: ActionOutcome.Done,
        displayId: Int,
    ): PostActionRead {
        val first = readDraft(displayId)
        if (latest == null || treeOrViewportChanged(latest, first)) {
            return PostActionRead(first, visualSig = null, changed = true, visualChange = VisualChange.NOT_CHECKED)
        }
        if (!options.screenshots) {
            return PostActionRead(first, visualSig = null, changed = false, visualChange = VisualChange.NOT_CHECKED)
        }
        val firstSig = captureVisualSignature(displayId)
        val firstVisual = compareVisual(latest.visualSignature, firstSig, done.focus, first.state)
        if (firstVisual == VisualChange.CHANGED || !done.ok || !action.mayRedrawLate()) {
            return PostActionRead(first, firstSig, firstVisual == VisualChange.CHANGED, firstVisual)
        }
        // A media card or toggle redraws after a service round trip; check once more before reporting no change.
        delay(LATE_CHANGE_MILLIS)
        val retry = readDraft(displayId)
        if (treeOrViewportChanged(latest, retry)) {
            return PostActionRead(retry, visualSig = null, changed = true, visualChange = VisualChange.NOT_CHECKED)
        }
        val retrySig = captureVisualSignature(displayId)
        val baseline = latest.visualSignature ?: firstSig
        val retryVisual = compareVisual(baseline, retrySig, done.focus, retry.state)
        val reported = if (retryVisual == VisualChange.CHANGED) {
            VisualChange.CHANGED
        } else if (latest.visualSignature == null) {
            VisualChange.NO_BASELINE
        } else {
            retryVisual
        }
        return PostActionRead(retry, retrySig ?: firstSig, retryVisual == VisualChange.CHANGED, reported)
    }

    private fun treeOrViewportChanged(before: Observation, after: ObservationDraft): Boolean =
        before.fingerprint != after.fingerprint || before.viewport != after.viewport || before.state.fingerprint() != after.state.fingerprint()

    private fun compareVisual(
        before: ByteArray?,
        after: ByteArray?,
        focus: PixelRect?,
        state: ScreenState,
    ): VisualChange {
        val whole = visuallyChanged(before, after)
        val near = focus?.let { visuallyChangedNear(before, after, it, state.width, state.height) }
        return when {
            whole == true || near == true -> VisualChange.CHANGED
            whole == null && near == null -> VisualChange.NO_BASELINE
            else -> VisualChange.UNCHANGED
        }
    }

    private suspend fun readDraft(displayId: Int): ObservationDraft {
        val raw = device.readScreen(displayId)
        val state = if (options.protectSystemBars) raw else raw.copy(systemAreas = emptyList())
        val ownPackage = device.ownPackage().takeUnless { options.observeOwnApp }
        val viewport = AndroidUseViewport.forDisplay(
            physicalWidth = state.width,
            physicalHeight = state.height,
            rotation = state.rotation,
            displayId = state.displayId,
            maxLogicalPixels = options.maxScreenshotPixels,
        )
        val selected = selectElements(state.nodes, ownPackage, state.systemAreas)
        val elements = elementIds(selected.take(options.maxElements))
        val content = selectContent(
            nodes = state.nodes,
            emittedElements = elements,
            ownPackage = ownPackage,
            systemAreas = state.systemAreas,
            jsonDescriptionActions = options.jsonDescriptionActions,
        )
        val coverage = state.evaluateSemanticCoverage(selected, content, ownPackage, options)
        val fingerprint = computeObservationFingerprint(state, viewport, elements, content.items, options.jsonDescriptionActions)
        return ObservationDraft(
            state = state,
            viewport = viewport,
            elements = elements,
            elementsTruncated = selected.size > options.maxElements,
            content = content.items,
            contentTruncated = content.truncated,
            coverage = coverage,
            fingerprint = fingerprint,
        )
    }

    private suspend fun finalizeObservation(
        runId: String,
        draft: ObservationDraft,
        mode: ScreenshotMode,
        previous: Observation?,
        progressHint: ProgressHint?,
        existingSig: ByteArray?,
    ): Observation {
        val decision = decideScreenshot(mode, draft, previous, progressHint)
        if (!decision.attach) {
            return book.record(runId, draft, capture = null, visualSignature = existingSig, decision.note, decision.reason)
        }
        val outcome = captureScreen(draft.viewport.displayId, draft.viewport)
        return book.record(
            runId = runId,
            draft = draft,
            capture = outcome.capture,
            visualSignature = outcome.capture?.signature ?: existingSig,
            screenshotNote = outcome.note,
            screenshotReason = decision.reason,
            screenshotError = outcome.error,
        )
    }

    private fun decideScreenshot(
        mode: ScreenshotMode,
        draft: ObservationDraft,
        previous: Observation?,
        progressHint: ProgressHint?,
    ): ScreenshotDecision = when {
        !options.screenshots -> ScreenshotDecision(false, SCREENSHOT_TEXT_ONLY, REASON_TEXT_ONLY)
        mode == ScreenshotMode.NEVER -> ScreenshotDecision(false, SCREENSHOT_SKIPPED, REASON_EXPLICIT_NEVER)
        mode == ScreenshotMode.ALWAYS -> ScreenshotDecision(true, SCREENSHOT_ATTACHED, REASON_EXPLICIT_ALWAYS)
        !options.smartScreenshots -> ScreenshotDecision(true, SCREENSHOT_ATTACHED, REASON_ALWAYS_BY_OPTION)
        previous == null -> ScreenshotDecision(true, SCREENSHOT_ATTACHED, REASON_FIRST_OBSERVATION)
        previous.state.packageName != draft.state.packageName -> ScreenshotDecision(true, SCREENSHOT_ATTACHED, REASON_PACKAGE_CHANGED)
        previous.viewport != draft.viewport -> ScreenshotDecision(true, SCREENSHOT_ATTACHED, REASON_VIEWPORT_CHANGED)
        progressHint != null -> ScreenshotDecision(true, SCREENSHOT_ATTACHED, progressHint.wireName)
        draft.coverage.needsVisual -> ScreenshotDecision(true, SCREENSHOT_ATTACHED, draft.coverage.reason ?: REASON_SPARSE_SEMANTICS)
        else -> ScreenshotDecision(false, SCREENSHOT_SKIPPED, REASON_SEMANTIC_SUFFICIENT)
    }

    private suspend fun captureScreen(displayId: Int, viewport: AndroidUseViewport): CaptureOutcome {
        return try {
            runner.bounded { beforeCapture() }
            val capture = device.capture(displayId, viewport)
            if (capture != null) {
                CaptureOutcome(capture, SCREENSHOT_ATTACHED, error = null)
            } else {
                CaptureOutcome(null, SCREENSHOT_UNAVAILABLE, error = null)
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            val detail = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
            CaptureOutcome(null, "$SCREENSHOT_FAILED_PREFIX$detail", error = detail)
        } finally {
            runner.boundedOnExit { afterCapture() }
        }
    }

    private suspend fun captureVisualSignature(displayId: Int): ByteArray? =
        try {
            runner.bounded { beforeCapture() }
            device.captureSignature(displayId)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            null
        } finally {
            runner.boundedOnExit { afterCapture() }
        }

    private fun parseDisplayId(args: JsonObject): Int? {
        val raw = args["displayId"] ?: return DEFAULT_DISPLAY_ID
        val value = args.int("displayId") ?: return null
        return value.takeIf { it >= 0 }
    }

    private fun invalidScreenshotMode(): ToolCallResult =
        failureResult(ARGUMENT_INVALID, "includeScreenshot must be 'auto', 'always', or 'never'.")

    private fun invalidDisplayId(): ToolCallResult =
        failureResult(ARGUMENT_INVALID, "displayId must be a non-negative integer.")

    private fun validateDisplay(displayId: Int): ToolCallResult? =
        when (val validation = device.validateDisplay(displayId)) {
            DisplayValidation.Valid -> null
            is DisplayValidation.Unsupported -> failureResult(UNSUPPORTED_DISPLAY, validation.message)
            is DisplayValidation.NotFound -> failureResult(DISPLAY_NOT_FOUND, validation.message)
        }

    private suspend fun announce(runId: String) {
        if (runId in announcedRuns) return
        if (announcedRuns.size >= MAX_ANNOUNCED_RUNS) announcedRuns.clear()
        announcedRuns += runId
        runner.bounded(options.runStartTimeoutMillis) { onRunStarted(runId) }
    }

    private class PostActionRead(
        val draft: ObservationDraft,
        val visualSig: ByteArray?,
        val changed: Boolean,
        val visualChange: VisualChange,
    )

    private class ScreenshotDecision(val attach: Boolean, val note: String, val reason: String)

    private class CaptureOutcome(val capture: ScreenCapture?, val note: String, val error: String?)
}

internal const val ARGUMENT_INVALID = "ARGUMENT_INVALID"
internal const val SERVICE_NOT_CONNECTED = "SERVICE_NOT_CONNECTED"
internal const val DEVICE_BUSY = "DEVICE_BUSY"
internal const val STALE_OBSERVATION = "STALE_OBSERVATION"
internal const val ELEMENT_NOT_FOUND = "ELEMENT_NOT_FOUND"
internal const val APP_NOT_FOUND = "APP_NOT_FOUND"
internal const val APP_AMBIGUOUS = "APP_AMBIGUOUS"
internal const val NOT_ADJUSTABLE = "NOT_ADJUSTABLE"
internal const val NOT_SCROLLABLE = "NOT_SCROLLABLE"
internal const val ACTION_FAILED = "ACTION_FAILED"
internal const val DEVICE_ERROR = "DEVICE_ERROR"
internal const val SYSTEM_AREA_BLOCKED = "SYSTEM_AREA_BLOCKED"
internal const val UNSUPPORTED_DISPLAY = "UNSUPPORTED_DISPLAY"
internal const val DISPLAY_NOT_FOUND = "DISPLAY_NOT_FOUND"
internal const val SCREENSHOT_ATTACHED = "attached"
internal const val SCREENSHOT_TEXT_ONLY = "disabled: model accepts text only"
internal const val SCREENSHOT_UNAVAILABLE = "unavailable: use the elements"
internal const val SCREENSHOT_FAILED_PREFIX = "failed: "
internal const val SCREENSHOT_SKIPPED = "Elements and content only. Pass includeScreenshot=\"always\" on android_observe or android_action if you need pixels."

internal const val REASON_TEXT_ONLY = "text_only"
internal const val REASON_EXPLICIT_NEVER = "explicit_never"
internal const val REASON_EXPLICIT_ALWAYS = "explicit_always"
internal const val REASON_ALWAYS_BY_OPTION = "always_by_option"
internal const val REASON_FIRST_OBSERVATION = "first_observation"
internal const val REASON_PACKAGE_CHANGED = "package_changed"
internal const val REASON_VIEWPORT_CHANGED = "viewport_changed"
internal const val REASON_SEMANTIC_SUFFICIENT = "semantic_sufficient"

private const val NOT_CONNECTED_MESSAGE = "The Android Use accessibility service is not connected."
private const val STALE_NODES_MESSAGE = "The screen was read again since that observation; act on the fresh one attached."
private const val SETTLE_QUIET_MILLIS = 400L
private const val SETTLE_MAX_MILLIS = 2_000L
private const val LATE_CHANGE_MILLIS = 900L
private const val MAX_ANNOUNCED_RUNS = 32
