package cc.noharry.agent.appserver.sample.notes

// guide:start hook
import cc.noharry.agent.session.CompletionCheckContext
import cc.noharry.agent.session.CompletionDecision
import cc.noharry.agent.session.CompletionHook

/** Canonical [CompletionHook] ensuring final replies never leak password-like secrets. */
object AskBeforeSavingSecrets : CompletionHook {
    override suspend fun check(context: CompletionCheckContext): CompletionDecision =
        if (SECRET.containsMatchIn(context.proposedResponse)) {
            CompletionDecision.Challenge(
                reason = "Secret-like token detected in response.",
                promptHint = "Avoid echoing password or passcode values verbatim in the final response.",
            )
        } else {
            CompletionDecision.Allow
        }

    private val SECRET = Regex("""password|passcode|\bpin\b|\b\d{6,}\b""", RegexOption.IGNORE_CASE)
}
// guide:end hook
