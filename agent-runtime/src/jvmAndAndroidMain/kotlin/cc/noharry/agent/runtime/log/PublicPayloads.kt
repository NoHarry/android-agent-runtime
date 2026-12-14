@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.records.RefField
import cc.noharry.agent.spi.SessionAttachmentRef
import cc.noharry.agent.spi.SessionJson
import cc.noharry.agent.spi.SessionEventPayload as P
import cc.noharry.agent.spi.SessionEventType as T

/**
 * Each record type's payload as its public mirror ([PublicEvents]), by section of the catalogue
 * (`docs/design/log-as-source-detail.md` 1.12); each function gives null for a type of another section.
 */
internal object PublicPayloads {
    fun thread(type: T, f: Fields): P? = when (type) {
        T.THREAD_CREATED -> P.ThreadCreated(f.str("id"), f.long("createdAt"), f.str("origin"), options(f.obj("options")), f.objOrNull("parent")?.let(::parent))
        T.THREAD_OPTIONS -> P.ThreadOptions(options(f.obj("set")), f.strings("reset"))
        T.THREAD_TITLE -> P.ThreadTitle(f.str("title"), f.str("source"))
        T.THREAD_VISIBILITY -> P.ThreadVisibility(f.bool("hidden"))
        T.RUN_STARTED -> P.RunStarted(
            f.str("kind"), f.int("attempt"), f.strOrNull("tag"), f.strOrNull("continues"), f.objOrNull("model")?.let(::model),
            f.strOrNull("scene"), f.strOrNull("workspace"), f.str("approvalPolicy"), f.strOrNull("ledgerSalt"), f.intOrNull("zoneOffsetMin"),
        )
        T.RUN_STATUS -> P.RunStatus(f.str("status"))
        T.RUN_FINISHED -> P.RunFinished(
            f.str("status"), f.str("finalResponse"), f.objOrNull("error")?.let(::failure), f.objOrNull("completion")?.let(::completion),
            f.jsonOrNull("result"), f.int("rounds"), f.int("toolCalls"), tokens(f.obj("usage")), f.flag("recovered"),
        )
        else -> null
    }

    fun input(type: T, f: Fields): P? = when (type) {
        T.USER_MESSAGE -> P.UserMessage(
            f.str("text"), f.strOrNull("shown"), f.objects("parts").map(::inputPart), f.str("origin"), f.strOrNull("answering"),
            f.objOrNull("report")?.let { P.StartedSubagentReport(it.str("key"), it.strings("children")) },
        )
        T.INPUT_RECEIVED -> P.InputReceived(f.str("requestId"), f.str("text"), f.strOrNull("shown"), f.strOrNull("answering"))
        T.INPUT_CONSUMED -> P.InputConsumed(f.str("requestId"), f.long("request"))
        T.INPUT_DROPPED -> P.InputDropped(f.str("requestId"), f.str("reason"))
        else -> null
    }

    fun model(type: T, f: Fields): P? = when (type) {
        T.REQUEST_HEADER -> P.RequestHeader(
            f.str("reason"), f.objects("system").map { P.SystemPart(it.strOrNull("text"), it.intOrNull("same")) },
            f.objects("tools").map(::tool), f.objOrNull("model")?.let(::model), f.strOrNull("cacheKey"), f.strOrNull("toolChoice"),
            f.obj("imageView").let { P.ImageView(it.bool("enabled"), it.int("keepNewest"), it.intOrNull("foldStep")) }, f.str("wire"),
        )
        T.REQUEST_TOOLS -> P.RequestTools(f.objects("added").map(::tool), f.strings("removed"), f.strings("order"))
        T.MODEL_REQUEST -> P.ModelRequest(
            f.str("purpose"), f.int("round"), f.int("attempt"), f.str("digest"), f.int("messages"), f.long("bytes"),
            f.objOrNull("compaction")?.let { P.Compaction(it.str("from"), it.str("to"), it.strings("except"), it.int("template")) },
            f.strOrNull("wire"),
        )
        T.MODEL_BLOCK -> P.ModelBlock(
            f.long("request"), f.int("index"), f.str("kind"), f.strOrNull("text"), f.strOrNull("signature"),
            f.objOrNull("search")?.let { P.Search(it.str("provider"), it.str("query"), it.intOrNull("results")) },
            f.longOrNull("startedAfter"),
        )
        T.TOOL_CALL -> P.ToolCall(f.long("request"), f.int("index"), f.str("callId"), f.strOrNull("writtenId"), f.str("name"), f.str("arguments"))
        T.MODEL_RESPONSE -> P.ModelResponse(
            f.long("request"), f.str("status"), f.int("blocks"), f.strOrNull("finish"), tokens(f.obj("usage")), f.strOrNull("model"),
            f.strOrNull("fingerprint"), f.longOrNull("flushMs"), f.longOrNull("firstEventMs"), f.long("durationMs"),
            f.objOrNull("error")?.let(::failure), f.jsonOrNull("replay"),
        )
        T.MODEL_RETRY -> P.ModelRetry(f.long("request"), f.int("attempt"), f.long("delayMs"), f.objOrNull("model")?.let(::model), f.objOrNull("fallback")?.let(::model), f.intOrNull("noticeAttempt"))
        T.ROUND_OUTCOME -> P.RoundOutcome(f.long("request"), f.str("outcome"), f.strings("dropped"), f.strings("corrections"))
        else -> null
    }

    fun surface(type: T, f: Fields, refs: Refs): P? = when (type) {
        T.MESSAGE -> P.Message(f.str("origin"), message(f.obj("m"), refs))
        T.HISTORY_EDIT -> P.HistoryEdit(
            f.str("op"), f.str("from"), f.strOrNull("to"), f.strings("except"),
            f.objects("messages").map { P.EditMessage(it.str("origin"), message(it.obj("m"), refs)) }, f.str("reason"),
        )
        else -> null
    }

    fun tools(type: T, f: Fields): P? = when (type) {
        T.TOOL_STARTED -> P.ToolStarted(
            f.str("callId"), f.str("name"), f.strOrNull("arguments"), f.str("source"), f.strOrNull("server"), f.bool("readOnly"), f.strOrNull("approvedBy"),
        )
        T.TOOL_RESULT -> P.ToolResult(
            f.str("callId"), f.str("name"), f.str("content"), f.objects("images").map(::image), f.bool("ok"), f.strOrNull("code"),
            f.strOrNull("status"), f.flag("retryable"), f.long("durationMs"),
            f.objOrNull("network")?.let { P.Network(it.str("domain"), it.str("decision"), it.intOrNull("status"), it.bool("truncated")) },
            f.objOrNull("file")?.let { P.FileChange(it.str("path"), it.int("added"), it.int("removed"), it.long("bytes")) },
            f.strOrNull("output"),
        )
        T.TOOLS_ACTIVATION -> P.ToolsActivation(
            f.objects("activated").map { P.ActivatedTool(it.str("name"), it.strOrNull("server"), it.str("source"), it.str("schema")) },
            f.strings("unavailable"), f.flag("inheritable"),
        )
        else -> null
    }

    fun interaction(type: T, f: Fields): P? = when (type) {
        T.QUESTION_ASKED -> P.QuestionAsked(f.strOrNull("callId"), f.str("text"), f.strings("choices"), f.bool("async"), f.longOrNull("expiresAt"), f.strOrNull("item"))
        T.QUESTION_CLOSED -> P.QuestionClosed(f.long("question"), f.str("by"), f.longOrNull("answer"))
        T.APPROVAL_ASKED -> P.ApprovalAsked(
            f.str("callId"), f.str("tool"), f.str("arguments"), f.strOrNull("domain"), f.str("reason"), f.bool("alwaysAsk"), f.str("policy"), f.long("expiresAt"),
        )
        T.APPROVAL_DECIDED -> P.ApprovalDecided(
            f.longOrNull("asked"), f.strOrNull("callId"), f.str("state"), f.str("by"), f.strOrNull("scope"), f.strOrNull("remember"),
            f.strOrNull("reason"), f.strOrNull("policy"),
        )
        T.LOOP_NOTICE -> P.LoopNotice(f.str("kind"), f.json("details"))
        T.OBLIGATION -> P.Obligation(f.str("id"), f.str("action"), f.str("status"), f.str("commit"), f.strOrNull("code"), f.flag("retryable"))
        T.TODO_SET -> P.TodoSet(f.objects("items").map { P.Todo(it.str("content"), it.str("status")) }, f.str("reason"))
        T.USAGE_RECORDED -> P.UsageRecorded(
            f.str("purpose"), f.str("model"), tokens(f.obj("usage")), f.int("requests"),
            f.objOrNull("about")?.let { P.UsageAbout(it.strOrNull("turn"), it.strOrNull("span")) }, f.intOrNull("zoneOffsetMin"),
        )
        T.SUBAGENT_SPAWNED -> P.SubagentSpawned(f.str("child"), f.strOrNull("agent"), f.str("label"), f.str("task"), f.str("callId"))
        T.SUBAGENT_SETTLED -> P.SubagentSettled(
            f.str("child"), f.str("state"), f.strOrNull("result"), f.strOrNull("error"), f.longOrNull("childSeq"), tokens(f.obj("usage")),
        )
        T.SUBAGENT_DELIVERED -> P.SubagentDelivered(f.strings("children"), f.str("via"), f.strOrNull("callId"), f.strOrNull("turn"))
        else -> null
    }

    fun host(type: T, f: Fields): P? = when (type) {
        T.FACT -> P.Fact(
            f.str("ns"), f.str("kind"), f.strOrNull("key"), f.json("body"),
            f.objOrNull("about")?.let { P.FactAbout(it.strOrNull("thread"), it.strOrNull("callId"), it.strOrNull("turn"), it.strOrNull("span")) },
        )
        T.DIAG -> P.Diagnostic(f.str("kind"), f.json("body"))
        T.LOG_REPAIRED -> P.LogRepaired(
            f.obj("closed").let { P.Closers(it.int("calls"), it.int("approvals"), it.int("questions"), it.int("inputs"), it.int("spans")) },
            f.longOrNull("salvagedFrom"),
            f.longOrNull("activityAt"),
        )
        T.HOST_CREATED -> P.HostCreated(f.long("createdAt"))
        T.DELIVERY_QUEUED -> P.DeliveryQueued(
            f.str("key"), f.str("plugin"), f.strOrNull("thread"), f.str("shown"), f.str("title"), f.str("forModel"), f.strOrNull("said"),
            (f.jsonOrNull("metadata") as? SessionJson.Object)
                ?: if (f.flag("showCard")) SessionJson.Object(mapOf("showCard" to SessionJson.Bool(true))) else null,
        )
        T.DELIVERY_CLAIMED -> P.DeliveryClaimed(f.str("key"), f.str("thread"), f.strOrNull("turn"), f.strOrNull("requestId"))
        T.DELIVERY_DONE -> P.DeliveryDone(f.str("key"), f.str("thread"), f.strOrNull("turn"), f.str("outcome"))
        else -> null
    }

    private fun options(f: Fields) = P.Options(
        f.objOrNull("model")?.let(::model), f.strOrNull("workspace"), f.strOrNull("scene"), f.strOrNull("instructions"), f.strOrNull("approvalPolicy"),
    )

    private fun parent(f: Fields) = P.Parent(f.str("thread"), f.long("seq"), f.str("callId"), f.int("depth"))

    private fun model(f: Fields) = P.ModelId(f.str("provider"), f.str("model"), f.strOrNull("variant"))

    private fun tokens(f: Fields) = P.Tokens(f.long("in"), f.long("out"), f.long("reasoning"), f.long("cacheRead"), f.long("cacheWrite"))

    private fun failure(f: Fields) = P.Failure(f.str("code"), f.str("message"), f.bool("recoverable"))

    private fun completion(f: Fields) = P.Completion(
        f.str("outcome"), f.int("requiredTotal"), f.int("requiredSucceeded"), f.int("requiredUnresolved"), f.strings("unresolvedCodes"), f.str("digest"),
    )

    private fun image(f: Fields) = P.Image(f.str("sha256"), f.str("mediaType"), f.long("bytes"), f.str("sourcePath"), f.str("detail"))

    private fun tool(f: Fields) = P.Tool(f.str("name"), f.str("schema"), f.strOrNull("description"), f.flag("deferred"))

    private fun inputPart(f: Fields) = P.InputPart(
        f.objOrNull("att")?.let { SessionAttachmentRef(it.str("sha256"), it.str("mediaType"), it.long("byteSize"), it.str("logicalName")) },
        f.objOrNull("img")?.let(::image),
        f.strOrNull("text"),
    )

    private fun message(f: Fields, refs: Refs) = P.MessageBody(
        role = f.str("role"),
        content = refs.text(RefField.CONTENT, f.element("content")),
        images = f.objects("images").map(::image),
        toolCallId = f.strOrNull("toolCallId"),
        toolName = f.strOrNull("toolName"),
        args = f.elementOrNull("args")?.let { refs.text(RefField.ARGS, it) },
        signature = f.strOrNull("signature"),
        reasoning = f.elementOrNull("reasoning")?.let { refs.text(RefField.REASONING, it) },
        said = f.strOrNull("said"),
        additions = f.strings("additions"),
    )
}
