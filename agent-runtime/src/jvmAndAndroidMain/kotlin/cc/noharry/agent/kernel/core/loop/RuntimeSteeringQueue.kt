@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop
import cc.noharry.agent.spi.PostUserInputRequest
import cc.noharry.agent.spi.PostUserInputResult
import cc.noharry.agent.kernel.core.tools.InputOriginState
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.trace.LoopSessionRecorder
import cc.noharry.agent.platform.PlatformClock
import cc.noharry.agent.platform.PlatformReentrantLock

/**
 * One input owner per run. Each run has its own lock, so host input for one session never waits on
 * another session's recorder; admission and normal terminal sealing share that per-run lock, and the
 * canonical RECEIVED fact is recorded before the input becomes drainable (a fact the log refuses, such
 * as key-like text, is left out of it). Facts are also queued for the loop to project onto the public
 * event stream at its next safe point.
 */
internal class RuntimeSteeringQueue(
    private val nowEpochMillis: () -> Long = { PlatformClock.currentTimeMillis() },
) {
    private val runsLock = PlatformReentrantLock()
    private val runs = linkedMapOf<String, InputRun>()

    /**
     * Admits a run before its loop attaches a recorder; facts are buffered until [open]. [log], the run's log, hears
     * each fact at once, with the call that asked a question, in the order the queue takes them.
     */
    fun admit(
        runId: String,
        sessionId: String,
        log: ((InteractionFact, String?) -> Unit)? = null,
        originState: InputOriginState? = null,
    ) {
        val run = runsLock.withLock {
            runs[runId] ?: run {
                // The first post can win the per-run lock as soon as the map lock is released.
                runs[runId] = InputRun(sessionId, log, originState, open = true)
                return
            }
        }
        run.lock.withLock {
            if (log != null) run.log = log
            if (originState != null) run.originState = originState
        }
    }

    fun open(context: MaterializerContext, recorder: LoopSessionRecorder) {
        val run = runsLock.withLock { runs.getOrPut(context.runId) { InputRun(context.sessionId) } }
        run.lock.withLock {
            if (context.inputOriginState != null) run.originState = context.inputOriginState
            val record: (InteractionFact) -> Unit = { recorder.recordInteraction(context, it) }
            run.recorder = record
            run.buffered.forEach(record)
            run.buffered.clear()
            run.open = true
        }
    }

    fun pause(runId: String) = withRun(runId) { open = false }

    fun resume(runId: String) = withRun(runId) { open = true }

    fun post(request: PostUserInputRequest): PostUserInputResult {
        val run = find(request.runId) ?: return PostUserInputResult.NotFound
        return run.lock.withLock {
            if (request.sessionId != null && request.sessionId != run.sessionId) return@withLock rejected("SESSION_MISMATCH")
            if (request.requestId.isBlank() || request.text.isBlank() || request.text.length > MAX_INPUT_CHARS) {
                return@withLock rejected("INVALID_INPUT")
            }
            run.accepted[request.requestId]?.let { previous ->
                return@withLock if (previous.text == request.text && previous.questionId == request.questionId && previous.origin == request.origin) {
                    PostUserInputResult.Duplicate
                } else rejected("REQUEST_ID_CONFLICT")
            }
            if (!run.open) return@withLock PostUserInputResult.RunNotActive
            val question = request.questionId?.let { run.questions[it] ?: return@withLock rejected("QUESTION_NOT_FOUND") }
            if (question != null && question.state != "PENDING") return@withLock rejected("QUESTION_ALREADY_ANSWERED")
            if (run.pending.size >= MAX_PENDING_INPUTS || run.accepted.size >= MAX_RUN_INPUTS) return@withLock rejected("INPUT_LIMIT")
            val input = RuntimeSteeringInput(request.runId, request.requestId, request.text, nowEpochMillis(), request.questionId, question?.text, request.origin)
            run.originState?.merge(request.origin)
            run.record(input.fact("RECEIVED"))
            run.accepted[request.requestId] = input
            run.pending.addLast(input)
            if (question != null) {
                val received = question.copy(state = "ANSWER_RECEIVED", inputRequestId = request.requestId)
                run.questions[question.questionId] = received
                run.record(received)
            }
            PostUserInputResult.Accepted
        }
    }

    fun drain(runId: String): List<RuntimeSteeringInput> = withRun(runId) {
        pending.toList().also { pending.clear(); inFlight.addAll(it) }
    } ?: emptyList()

    /** Marks inputs of a completed model request as consumed; the question becomes ANSWERED. */
    fun consumed(input: RuntimeSteeringInput) = withRun(input.runId) {
        if (!inFlight.remove(input)) return@withRun
        record(input.fact("CONSUMED"))
        input.questionId?.let { id ->
            questions[id]?.copy(state = "ANSWERED")?.also { questions[id] = it; record(it) }
        }
    }

    fun inFlight(runId: String): List<RuntimeSteeringInput> = withRun(runId) { inFlight.toList() } ?: emptyList()

    /** Registers the run's async [questions], which the call [callId] asked. */
    fun questions(runId: String, questions: List<InteractionFact>, callId: String? = null): List<InteractionFact> {
        val run = checkNotNull(find(runId)) { "Run is not active" }
        return run.lock.withLock {
            check(run.open) { "Run is not active" }
            check(run.questions.size + questions.size <= MAX_RUN_QUESTIONS) { "Question limit reached" }
            val batch = ++run.questionBatch
            val identified = questions.mapIndexed { index, question -> question.copy(questionId = "$runId/questions/$batch/$index") }
            identified.forEach {
                run.record(it, callId = callId)
                run.questions[it.questionId] = it
            }
            identified
        }
    }

    /** False keeps the loop alive to consume input accepted during its last model request. */
    fun sealIfIdle(runId: String): Boolean = withRun(runId) {
        if (pending.isNotEmpty()) return@withRun false
        open = false
        true
    } ?: true

    /** Closes admission; unconsumed input and open questions are recorded with [reason]. Idempotent. */
    fun close(runId: String, reason: String) = withRun(runId) {
        open = false
        originState = null
        (pending + inFlight).forEach { record(it.fact("UNCONSUMED", reason)) }
        pending.clear()
        inFlight.clear()
        questions.values.filter { it.state == "PENDING" || it.state == "ANSWER_RECEIVED" }.forEach {
            val expired = it.copy(state = "EXPIRED", reason = reason)
            record(expired)
            questions[it.questionId] = expired
        }
    } ?: Unit

    /** Facts recorded since the last take, in canonical order, for the loop's public projection. */
    fun takePublicFacts(runId: String): List<InteractionFact> = withRun(runId) {
        publicPending.toList().also { publicPending.clear() }
    } ?: emptyList()

    /** Forgets the run; [reason] labels anything still open, so pass the terminal status when it is known. */
    fun clear(runId: String, reason: String = "RUN_CLOSED") {
        close(runId, reason)
        runsLock.withLock { runs.remove(runId) }
    }

    private fun find(runId: String): InputRun? = runsLock.withLock { runs[runId] }

    private inline fun <T> withRun(runId: String, block: InputRun.() -> T): T? {
        val run = find(runId) ?: return null
        return run.lock.withLock { run.block() }
    }

    private class InputRun(
        val sessionId: String,
        var log: ((InteractionFact, String?) -> Unit)? = null,
        var originState: InputOriginState? = null,
        var open: Boolean = false,
    ) {
        val lock = PlatformReentrantLock()
        var recorder: ((InteractionFact) -> Unit)? = null
        val buffered = mutableListOf<InteractionFact>()
        val publicPending = mutableListOf<InteractionFact>()
        val accepted = linkedMapOf<String, RuntimeSteeringInput>()
        val pending = ArrayDeque<RuntimeSteeringInput>()
        val inFlight = mutableListOf<RuntimeSteeringInput>()
        val questions = linkedMapOf<String, InteractionFact>()
        var questionBatch = 0

        fun record(fact: InteractionFact, public: Boolean = true, callId: String? = null) {
            log?.invoke(fact, callId)
            recorder?.invoke(fact) ?: buffered.add(fact)
            if (public) publicPending += fact
        }
    }

    private fun rejected(code: String) = PostUserInputResult.Rejected(code)

    private companion object {
        const val MAX_INPUT_CHARS = 16_384
        const val MAX_PENDING_INPUTS = 64
        const val MAX_RUN_INPUTS = 256
        const val MAX_RUN_QUESTIONS = 32
    }
}

internal data class RuntimeSteeringInput(
    val runId: String,
    val requestId: String,
    val text: String,
    val createdAtEpochMillis: Long,
    val questionId: String? = null,
    val questionText: String? = null,
    val origin: cc.noharry.agent.InputOrigin? = null,
) {
    fun fact(state: String, reason: String = "") = InteractionFact(
        kind = "INPUT", state = state, inputRequestId = requestId,
        questionId = questionId.orEmpty(), text = text, reason = reason,
    )
}
