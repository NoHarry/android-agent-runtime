@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.thread

import cc.noharry.agent.*
import cc.noharry.agent.spi.PendingConfirmation
import cc.noharry.agent.runtime.log.records.DecidedBy
import cc.noharry.agent.runtime.webFetchApprovalHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Decision ownership is atomic; expiry and cancellation compete with responses on the same lock. Its id is the seq of
 * its `approval.asked` in the thread's log, given once the ask is appended ([bind]); a host is shown it only then.
 */
internal class ThreadApproval(
    pending: PendingConfirmation,
    override val expiresAt: Long,
    private val clock: () -> Long,
    private val liveOrigin: (() -> InputOrigin?)? = null,
) : Approval() {
    @Volatile override var id: String = ""
        private set

    /** The call the approval is for. */
    val callId: String = pending.idempotencyKey

    /** Names the approval by its `approval.asked` record's [seq]; the first name stays. */
    fun bind(seq: Long) = synchronized(this) { if (id.isEmpty()) id = seq.toString() }

    /** Whether its ask is in the log, so a host may be shown it. */
    val bound: Boolean get() = id.isNotEmpty()
    override val turnId = pending.runId
    override val tool = pending.toolName.orEmpty()
    override val arguments = pending.argumentsJson ?: "{}"
    override val domain = approvalDomain(tool, arguments) ?: "web_fetch:invalid"
    override val reason = pending.prompt
    override val alwaysAsk = pending.alwaysAsk
    private val initialOrigin: InputOrigin? = pending.origin
    @Volatile private var decidedOrigin: InputOrigin? = null
    override val origin: InputOrigin?
        get() = if (state == ApprovalState.PENDING) {
            liveOrigin?.invoke() ?: initialOrigin
        } else {
            decidedOrigin
        }
    private val decision = CompletableDeferred<ApprovalState>()
    @Volatile override var state: ApprovalState = ApprovalState.PENDING
        private set
    @Volatile var scope: ApprovalScope = ApprovalScope.ONCE
        private set
    @Volatile var approvedBy: ApprovalSource? = null
        private set
    /** Whether a policy decided the approval (`DENY_ALL` refused it, or `APPROVE_ALL` or a remembered area allowed it). */
    @Volatile var byPolicy: Boolean = false
        private set
    override val status: ItemStatus get() = when (state) {
        ApprovalState.PENDING -> ItemStatus.IN_PROGRESS
        ApprovalState.APPROVED -> ItemStatus.COMPLETED
        else -> ItemStatus.DECLINED
    }

    override suspend fun approve(scope: ApprovalScope): RespondResult = respond(ApprovalState.APPROVED, scope)
    override suspend fun deny(reason: String?): RespondResult = respond(ApprovalState.DENIED, ApprovalScope.ONCE)

    private fun respond(
        value: ApprovalState, scope: ApprovalScope, source: ApprovalSource = ApprovalSource.USER, policy: Boolean = false,
    ): RespondResult = synchronized(this) {
        if (state == ApprovalState.PENDING && clock() >= expiresAt) complete(ApprovalState.EXPIRED)
        when (state) {
            ApprovalState.EXPIRED -> RespondResult.EXPIRED
            ApprovalState.CANCELLED -> RespondResult.NOT_FOUND
            ApprovalState.PENDING -> {
                this.scope = if (alwaysAsk) ApprovalScope.ONCE else scope
                approvedBy = source.takeIf { value == ApprovalState.APPROVED }
                byPolicy = policy
                complete(value)
                RespondResult.ACCEPTED
            }
            else -> RespondResult.ALREADY_ANSWERED
        }
    }

    /** What [policy] decides while the person has not answered; only DENY_ALL decides a call that always asks. */
    fun applyPolicy(policy: ApprovalPolicy, remembered: Boolean) {
        if (alwaysAsk && policy != ApprovalPolicy.DENY_ALL) return
        when (policy) {
            ApprovalPolicy.APPROVE_ALL -> respond(ApprovalState.APPROVED, ApprovalScope.ONCE, ApprovalSource.AUTOMATIC, policy = true)
            ApprovalPolicy.DENY_ALL -> respond(ApprovalState.DENIED, ApprovalScope.ONCE, policy = true)
            ApprovalPolicy.REMEMBER -> if (remembered) respond(ApprovalState.APPROVED, ApprovalScope.THREAD, ApprovalSource.REMEMBERED, policy = true)
            ApprovalPolicy.ASK -> Unit
        }
    }

    suspend fun await(): ApprovalState {
        val remaining = (expiresAt - clock()).coerceAtLeast(0)
        if (withTimeoutOrNull(remaining) { decision.await() } == null) synchronized(this) { complete(ApprovalState.EXPIRED) }
        return state
    }

    fun cancel() = synchronized(this) { complete(ApprovalState.CANCELLED) }

    fun snapshot(): Approval = cc.noharry.agent.runtime.log.projections.LoggedApproval(id, turnId, tool, arguments, domain, reason, expiresAt, status, state, alwaysAsk)

    private fun complete(value: ApprovalState) {
        if (state != ApprovalState.PENDING) return
        decidedOrigin = liveOrigin?.invoke() ?: initialOrigin
        state = value
        decision.complete(value)
    }
}

/** Who decided this approval, as the span's `approval.decided` names it. */
internal fun ThreadApproval.decidedBy(): DecidedBy = when {
    state == ApprovalState.EXPIRED -> DecidedBy.EXPIRY
    state == ApprovalState.APPROVED -> approvedBy?.decidedBy() ?: DecidedBy.USER
    byPolicy -> DecidedBy.POLICY
    else -> DecidedBy.USER
}

/** An approval's source as the span's `approval.decided` names it. */
internal fun ApprovalSource.decidedBy(): DecidedBy = when (this) {
    ApprovalSource.USER -> DecidedBy.USER
    ApprovalSource.REMEMBERED -> DecidedBy.REMEMBERED
    ApprovalSource.AUTOMATIC -> DecidedBy.AUTOMATIC
}

/** A decision a policy makes without asking, and who made it (null for a denial). */
internal data class AutomaticApproval(val state: ApprovalState, val source: ApprovalSource?)

/**
 * What [policy] decides without asking the person, or null to ask. Besides the thread's remembered areas, a web host
 * the person approved earlier in the same turn is not asked again, as before turns waited for approvals themselves.
 * A call that [alwaysAsk]s is only ever refused without asking (DENY_ALL).
 */
internal fun automaticApproval(
    policy: ApprovalPolicy,
    domain: String?,
    remembered: () -> Set<String>,
    approvedThisTurn: Set<String>,
    alwaysAsk: Boolean = false,
): AutomaticApproval? = when {
    policy == ApprovalPolicy.DENY_ALL -> AutomaticApproval(ApprovalState.DENIED, null)
    alwaysAsk -> null
    policy == ApprovalPolicy.APPROVE_ALL -> AutomaticApproval(ApprovalState.APPROVED, ApprovalSource.AUTOMATIC)
    domain == null -> null
    policy == ApprovalPolicy.REMEMBER && domain in remembered() -> AutomaticApproval(ApprovalState.APPROVED, ApprovalSource.REMEMBERED)
    domain.startsWith(WEB_FETCH_AREA) && domain in approvedThisTurn -> AutomaticApproval(ApprovalState.APPROVED, ApprovalSource.USER)
    else -> null
}

internal fun isTurnRememberedArea(domain: String?): Boolean = domain?.startsWith(WEB_FETCH_AREA) == true

private const val WEB_FETCH_AREA = "web_fetch:"

/** Invalid network targets cannot create a remembered approval for a broader area. */
internal fun approvalDomain(tool: String, arguments: String): String? {
    if (tool.startsWith("mcp__")) {
        val qualified = tool.removePrefix("mcp__")
        return "mcp:${qualified.substringBefore("__")}:${qualified.substringAfter("__", "")}"
    }
    if (tool == "web_fetch") return webFetchApprovalHost(arguments)?.let { "$WEB_FETCH_AREA$it" }
    return "tool:$tool"
}
