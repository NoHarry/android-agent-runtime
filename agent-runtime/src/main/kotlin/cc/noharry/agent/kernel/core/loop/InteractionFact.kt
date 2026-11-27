package cc.noharry.agent.kernel.core.loop

/**
 * A fact of a run's steering queue: an input received, consumed or left unconsumed ([kind] `INPUT`), or an async
 * question pending, answered or expired ([kind] `QUESTION`). The span logs it as `input.*` and `question.*` records
 * (`docs/design/log-as-source-detail.md` 1.12) and the run's events show it; [questionId] is the queue's own id of a
 * question, which only the span maps to the question's item.
 */
internal data class InteractionFact(
    val kind: String,
    val state: String,
    val inputRequestId: String = "",
    val questionId: String = "",
    val text: String = "",
    val options: List<String> = emptyList(),
    val reason: String = "",
)
