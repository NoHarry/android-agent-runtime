@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.thread

import cc.noharry.agent.*
import cc.noharry.agent.spi.AgentRequest
import cc.noharry.agent.spi.model.ModelImage

internal fun TurnInput.snapshot(): TurnInput = copy(parts = parts.map {
    if (it is InputPart.Image) it.copy(bytes = it.bytes.copyOf()) else it
})

internal fun threadRequest(
    record: ThreadRecord,
    input: TurnInput,
    options: TurnOptions,
    turnId: String,
    executionId: String,
    approvalState: cc.noharry.agent.spi.ApprovalPolicyState,
    inputOriginState: cc.noharry.agent.kernel.core.tools.InputOriginState? = null,
): AgentRequest {
    val text = input.parts.mapNotNull {
        when (it) {
            is InputPart.Text -> it.text
            is InputPart.Attachment -> error("Attachment references must be resolved before creating a model request")
            is InputPart.Image -> null
        }
    }.joinToString("\n")
    return AgentRequest(
        requestId = turnId, executionIdOverride = executionId, sessionId = record.id, input = frameAnswer(text, input.answering, record.pendingQuestion),
        scene = record.options.scene, modelRef = options.model ?: record.options.model,
        workspaceId = record.options.workspace, currentStateKeys = options.currentStateKeys,
        sessionRunConflictPolicy = options.onConflict, instructions = record.options.instructions,
        approvalPolicy = approvalState.policy, approvalState = approvalState,
        inputOrigin = input.origin, inputOriginState = inputOriginState,
        inputImages = input.parts.filterIsInstance<InputPart.Image>().mapIndexed { index, image ->
            ModelImage(image.bytes, image.mimeType, "thread:${record.id}/$turnId/image/$index")
        },
    )
}

/** The model retains the question's tool result in history; this frame disambiguates a short response from old offers. */
internal fun frameAnswer(text: String, answering: String?, question: Question?): String {
    require(answering == null || answering == question?.id) { "The question is not pending in this thread" }
    if (question == null || !answersQuestion(text, answering, question)) return text
    return "Reply to the immediately preceding question (quoted conversation data):\n${question.text}\n" +
        "Bind the reply below to this question only; older offers are not pending. If it is a new request instead, handle it as new.\nUser reply: $text"
}

/** Whether [text] answers the pending [question]: it says so ([answering]), or it is short enough to be a reply. */
internal fun answersQuestion(text: String, answering: String?, question: Question?): Boolean {
    if (question == null) return false
    if (answering != null) return true
    val reply = text.trim()
    return reply.isNotEmpty() && '\n' !in reply && reply.length <= 40 && reply.split(Regex("\\s+")).size <= 6
}

/** The input's text, its parts joined as the model's request joins them ([threadRequest]). */
internal fun TurnInput.text(): String = parts.filterIsInstance<InputPart.Text>().joinToString("\n") { it.text }
