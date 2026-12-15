package cc.noharry.agent.appserver.runtime
import cc.noharry.agent.appserver.evidence.DiagnosticWrites
import cc.noharry.agent.appserver.evidence.RuntimeEventDispatchEvidence
import cc.noharry.agent.appserver.mcp.McpProgressiveEvidenceCollector
import cc.noharry.agent.appserver.mcp.McpProgressiveEvidenceRecorder
import cc.noharry.agent.appserver.tools.failureText
import cc.noharry.agent.appserver.tools.isCallFailure
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.TurnInput
import cc.noharry.agent.appserver.runtime.RuntimeTurnRequest
import cc.noharry.agent.AgentRuntime
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

internal fun CoroutineScope.launchRuntime(
    runtime: AgentRuntime,
    request: RuntimeTurnRequest,
    evidenceRecorder: McpProgressiveEvidenceRecorder?,
    onEvent: suspend (ThreadEvent) -> Unit,
    onStopped: () -> Unit,
    onFailure: (String?) -> Unit,
    onFinally: suspend (RuntimeEventDispatchEvidence) -> Unit,
    onCompleted: (Job) -> Unit,
): Job {
    val job = launch {
        collectRuntime(
            runtime, request, evidenceRecorder,
            onEvent, onStopped, onFailure, onFinally,
        )
    }
    job.invokeOnCompletion { launch { onCompleted(job) } }
    return job
}

internal suspend fun collectRuntime(
    runtime: AgentRuntime,
    request: RuntimeTurnRequest,
    evidenceRecorder: McpProgressiveEvidenceRecorder?,
    onEvent: suspend (ThreadEvent) -> Unit,
    onStopped: () -> Unit,
    onFailure: (String?) -> Unit,
    onFinally: suspend (RuntimeEventDispatchEvidence) -> Unit,
) = coroutineScope {
    val eventProbe = RuntimeEventDispatchProbe()
    val eventDispatcher = RuntimeEventDispatcher(this, onEvent, eventProbe)
    val observers = ExecutionObservers(this, request.requestId, eventDispatcher::dispatch) {
        (it as? ExecutionMessage.Runtime)?.let { message -> McpProgressiveEvidenceCollector.record(message.event, evidenceRecorder) }
    }
    var drainUiEvents = true
    try {
        withContext(Dispatchers.IO) {
            val speechBusy = java.util.concurrent.atomic.AtomicBoolean(false)
            val speech = invokeTextAnnouncerBounded("voice textAnnouncer", speechBusy) {
                RuntimeVoice.port.textAnnouncer(this) { text, final ->
                    ExecutionEvents.publish(request.requestId, ExecutionMessage.Speech(text, final))
                }
            }
            request.thread(runtime).runStreamed(TurnInput(listOf(cc.noharry.agent.InputPart.Text(request.input)), shown = request.shown), request.options()).collect { sdkEvent ->
                val event = runtime.hostEvent(sdkEvent, request.sessionId)
                ExecutionEvents.publish(request.requestId, ExecutionMessage.Runtime(event))
                if (speech != null) {
                    invokeTextAnnouncerBounded("voice textAnnouncer observe", speechBusy) {
                        speech.observe(RuntimeRunScope(request.requestId, request.sessionId), event) { true }
                    }
                }
            }
        }
    } catch (error: CancellationException) {
        drainUiEvents = false
        ExecutionEvents.publish(request.requestId, ExecutionMessage.Stopped)
        onStopped()
    } catch (error: Throwable) {
        // An Error too (a class or native library missing at run time): the turn fails saying so, never silently.
        if (!error.isCallFailure()) throw error
        val message = if (error is Exception) error.message else error.failureText()
        ExecutionEvents.publish(request.requestId, ExecutionMessage.Failure(message ?: "Runtime failed"))
        onFailure(message)
    } finally {
        withContext(NonCancellable) {
            val observerFailure = observers.closeAndJoin(drainUiEvents)
            try { DiagnosticWrites.flush(request.requestId) } catch (error: Exception) {
                ExecutionEvents.publish(request.requestId, ExecutionMessage.Failure("Diagnostic log write failed"))
                onFailure(error.message)
            }
            val dispatchFailure = eventDispatcher.closeAndJoin(drainUiEvents)
            if (dispatchFailure != null) ExecutionEvents.publish(request.requestId, ExecutionMessage.ObserverIssue("ui"))
            observerFailure?.let { error ->
                ExecutionEvents.publish(request.requestId, ExecutionMessage.Failure("Execution observer failed"))
                onFailure(error.message)
            }
            try { onFinally(eventProbe.snapshot()) } finally {
                ExecutionEvents.publish(request.requestId, ExecutionMessage.Ended)
                ExecutionEvents.closeRun(request.requestId)
            }
        }
    }
}

private class RuntimeEventDispatcher(
    scope: CoroutineScope,
    private val onEvent: suspend (ThreadEvent) -> Unit,
    private val probe: RuntimeEventDispatchProbe,
) {
    private val events = Channel<ThreadEvent>(512)
    private val pending = AtomicInteger(0)
    @Volatile private var failure: Throwable? = null

    private val job = scope.launch {
        for (event in events) {
            yield()
            dispatchOne(event)
        }
    }

    fun dispatch(event: ThreadEvent) {
        failure?.let { throw RuntimeException("Debug event dispatch failed.", it) }
        val startedAt = probe.mark()
        val queueDepth = pending.incrementAndGet()
        val result = events.trySend(event)
        probe.recordEnqueue(startedAt, queueDepth)
        if (result.isFailure) {
            pending.decrementAndGet()
            throw RuntimeException("Debug event dispatch queue closed.", result.exceptionOrNull())
        }
    }

    suspend fun closeAndJoin(drain: Boolean): Throwable? {
        if (drain) {
            events.close()
            job.join()
        } else {
            events.cancel()
            job.join()
        }
        return failure
    }

    private suspend fun dispatchOne(event: ThreadEvent) {
        val startedAt = probe.mark()
        try {
            onEvent(event)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            failure = error
        } finally {
            pending.decrementAndGet()
            probe.recordHandle(startedAt)
        }
    }
}

private class RuntimeEventDispatchProbe(
    private val nowNanos: () -> Long = { System.nanoTime() },
) {
    private val lock = Any()
    private var eventCount = 0
    private var maxQueueDepth = 0
    private var enqueueDurationNanos = 0L
    private var handleDurationNanos = 0L
    private var maxHandleDurationNanos = 0L

    fun mark(): Long = nowNanos()

    fun recordEnqueue(startedAt: Long, queueDepth: Int) {
        synchronized(lock) {
            eventCount += 1
            maxQueueDepth = maxOf(maxQueueDepth, queueDepth)
            enqueueDurationNanos += nowNanos() - startedAt
        }
    }

    fun recordHandle(startedAt: Long) {
        val elapsed = nowNanos() - startedAt
        synchronized(lock) {
            handleDurationNanos += elapsed
            maxHandleDurationNanos = maxOf(maxHandleDurationNanos, elapsed)
        }
    }

    fun snapshot(): RuntimeEventDispatchEvidence =
        synchronized(lock) {
            RuntimeEventDispatchEvidence(
                eventCount = eventCount,
                maxQueueDepth = maxQueueDepth,
                enqueueDurationMs = enqueueDurationNanos.toMillis(),
                handleDurationMs = handleDurationNanos.toMillis(),
                maxHandleDurationMs = maxHandleDurationNanos.toMillis(),
            )
        }
}

private fun Long.toMillis(): Long = this / 1_000_000L
