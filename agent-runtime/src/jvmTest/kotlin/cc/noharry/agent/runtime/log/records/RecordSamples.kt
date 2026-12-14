package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ApprovalSource
import cc.noharry.agent.ThreadOption
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.context.TodoStatus
import cc.noharry.agent.kernel.core.tools.DynamicToolSource
import cc.noharry.agent.runtime.log.obj
import cc.noharry.agent.spi.RuntimeActionStatus
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.SessionAttachmentRef
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Payloads of every record type: [full] sets every field, [minimal] only the required ones. */
internal object RecordSamples {
    private val MODEL = ModelRef("openai-compatible", "model-a", "high")
    private val USAGE = LoggedUsage(input = 1200, output = 80, reasoning = 30, cacheRead = 1024, cacheWrite = 0)
    private val IMAGE = LoggedImage("a".repeat(64), "image/png", 4, "/workspace/shot.png", "auto")
    private val TOOL = LoggedTool("read_file", """{"type":"object","properties":{"path":{"type":"string"}}}""", "Reads a file.", true)

    /** A JSON object with a number whose literal text is kept, and nested values. */
    private val BODY: JsonObject = Json.parseToJsonElement("""{"n":1.50,"list":[1,"two",null,true],"o":{"k":"中文"}}""") as JsonObject

    private val MESSAGE = LoggedMessage(
        role = "assistant",
        content = LoggedText.Ref(7),
        images = listOf(IMAGE),
        toolCallId = "call_1",
        toolName = "read_file",
        args = LoggedText.Ref(5),
        signature = "sig",
        reasoning = LoggedText.Inline("thinking \"quoted\"\n"),
        said = "Let me look.",
        additions = listOf("web_fetch"),
    )

    val full: List<RecordPayload> = listOf(
        ThreadCreatedRecord(
            "thread-1", 1_731_628_800_123, ThreadOrigin.SUBAGENT,
            ThreadOptionsJson(MODEL, "/workspace", "car", "Be brief.", ApprovalPolicy.REMEMBER),
            ParentRef("parent-1", 41, "call_9", 1),
        ),
        ThreadOptionsRecord(
            OptionsChange(MODEL, "/w", "home", "Plain.", ApprovalPolicy.ASK),
            listOf(ThreadOption.MODEL, ThreadOption.INSTRUCTIONS),
        ),
        ThreadTitleRecord("Trip plan", TitleSource.AUTO),
        ThreadVisibilityRecord(true),
        RunStartedRecord(RunKind.MODEL, 2, "voice", "span-0", MODEL, "car", "/w", ApprovalPolicy.ASK, "salt", 480),
        RunStatusRecord(RunStatus.WAITING_FOR_APPROVAL),
        RunFinishedRecord(
            TurnStatus.FAILED, "Done.", TurnError("PROCESS_ENDED", "The app stopped.", recoverable = true),
            CompletionJson(RuntimeCompletionOutcome.PARTIAL, 2, 1, 1, listOf("NOT_COMMITTED"), "d1"),
            BODY, rounds = 3, toolCalls = 4, usage = USAGE, recovered = true,
        ),
        UserMessageRecord(
            "Open the window", "open the window please",
            listOf(InputPart.Attachment(SessionAttachmentRef("b".repeat(64), "text/plain", 12, "notes.txt")), InputPart.Image(IMAGE)),
            UserInputOrigin.ANSWER, "q-1",
            report = StartedSubagentReport("subagent:" + "d".repeat(64), listOf("parent-sub-1", "parent-sub-2")),
        ),
        InputReceivedRecord("req-2", "and the sunroof", "And the sunroof!", "q-2"),
        InputConsumedRecord("req-2", 14),
        InputDroppedRecord("req-3", "PROCESS_ENDED"),
        RequestHeaderRecord(
            HeaderReason.FALLBACK, listOf(SystemPart.Same(0), SystemPart.Text("Context: today")), listOf(TOOL, LoggedTool("finish", "{}")),
            MODEL, "cache-1", "auto", ImageViewJson(enabled = true, keepNewest = 4), "openai-chat model=a stream=true",
        ),
        RequestToolsRecord(listOf(TOOL), listOf("web_fetch"), listOf("finish", "read_file")),
        ModelRequestRecord(
            RequestPurpose.COMPACTION, 2, 1, "sha256:" + "c".repeat(64), 12, 40_000, CompactionRange(NodeId(3), NodeId(9, 1), 2, listOf(NodeId(5))),
            "openai-chat model=a stream=true",
        ),
        ModelBlockRecord(10, 0, BlockKind.SEARCH, "found", "sig", SearchJson("web", "weather", 5), startedAfter = 10),
        ToolCallRecord(10, 1, "call_1#2", "call_1", "read_file", """{"path":"a.txt"}"""),
        ModelResponseRecord(
            10, ResponseStatus.FAILED, 3, "tool_calls", USAGE, "model-a-2026", "fp", 4, 380, 2_100,
            TurnError("MODEL_HTTP_ERROR", "502", recoverable = true), BODY,
        ),
        ModelRetryRecord(10, 2, 1_000, MODEL, ModelRef("other", "model-b"), noticeAttempt = 1),
        RoundOutcomeRecord(10, RoundOutcomeKind.PAUSED, listOf("call_3", "call_4"), listOf(RoundCorrection.FINISH_RETRY)),
        MessageRecord(MessageOrigin.ROUND, MESSAGE),
        HistoryEditRecord(
            EditOp.REPLACE, NodeId(20), NodeId(24, 0),
            listOf(MessageRecord(MessageOrigin.SUMMARY, LoggedMessage("user", LoggedText.Inline("Summary.")))), EditReason.COMPACTION,
            listOf(NodeId(22)),
        ),
        ToolStartedRecord("call_1", "read_file", """{"path":"a"}""", DynamicToolSource.BACKEND, "files", readOnly = false, ApprovalSource.USER),
        ToolResultRecord(
            "call_1", "read_file", "contents", listOf(IMAGE), ok = false, "E_IO", "error", retryable = true, durationMs = 12,
            network = NetworkJson("example.org", "allowed", 200, truncated = true), file = FileJson("a.txt", 3, 1, 120),
            output = "exit 0",
        ),
        ToolsActivationRecord(listOf(ActivatedTool("read_file", "files", "schema_json", "d".repeat(64))), listOf("old_tool"), inheritable = true),
        QuestionAskedRecord("call_2", "Which one?", listOf("A", "B"), async = true, 1_731_628_900_000, "turn-1:item:4"),
        QuestionClosedRecord(30, QuestionClosedBy.ANSWER, 33),
        ApprovalAskedRecord("call_3", "web_fetch", """{"url":"https://example.org"}""", "example.org", "network", true, ApprovalPolicy.ASK, 1_731_629_000_000),
        ApprovalDecidedRecord(35, "call_3", ApprovalDecision.APPROVED, DecidedBy.USER, ApprovalScope.THREAD, "example.org", "imported", ApprovalPolicy.REMEMBER),
        LoopNoticeRecord(LoopNoticeKind.REPEAT_CALL, BODY),
        ObligationRecord("o-1", "open_window", RuntimeActionStatus.FAILED, RuntimeCommitStatus.UNKNOWN, "TIMEOUT", retryable = true),
        TodoSetRecord(listOf(TodoJson("Look", TodoStatus.completed), TodoJson("Act", TodoStatus.in_progress)), TodoReason.TOOL),
        UsageRecordedRecord("judge", "model-a", USAGE, 2, UsageAbout("turn-1", "span-1"), -300),
        SubagentSpawnedRecord("child-1", "researcher", "Research", "Find the hours.", "call_4"),
        SubagentSettledRecord("child-1", SettledState.TIMED_OUT, "partial", "Stopped after 60 seconds.", 88, USAGE),
        SubagentDeliveredRecord(listOf("child-1", "child-2"), DeliveredVia.WAIT_AGENT, "call_5", "turn-2"),
        FactRecord("plans", "fired", "plans:p1:1731628800000", BODY, FactAbout("thread-1", "call_6", "turn-3", "span-3")),
        DiagRecord(DiagKind.TRACE, BODY),
        LogRepairedRecord(ClosedCounts(1, 2, 3, 4, 5), salvagedFrom = 17, activityAt = 1_000),
        HostCreatedRecord(1_731_628_800_123),
        DeliveryQueuedRecord("plans:p1", "plans", "thread-1", "Reminder", "Plans", "Remind the person.", "Time to go.", BODY),
        DeliveryClaimedRecord("plans:p1", "thread-1", "dlv-0123456789abcdef", "dlv-0123456789abcdef"),
        DeliveryDoneRecord("plans:p1", "thread-1", "dlv-0123456789abcdef", DeliveryOutcome.STEERED),
    )

    val minimal: List<RecordPayload> = listOf(
        ThreadCreatedRecord("t", 0, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK)),
        ThreadOptionsRecord(OptionsChange()),
        ThreadVisibilityRecord(false),
        RunStartedRecord(RunKind.RECORDED, 1, approvalPolicy = ApprovalPolicy.DENY_ALL),
        RunFinishedRecord(TurnStatus.COMPLETED, "", rounds = 0, toolCalls = 0, usage = LoggedUsage()),
        UserMessageRecord(""),
        InputReceivedRecord("r", ""),
        RequestHeaderRecord(HeaderReason.INITIAL, emptyList(), emptyList(), imageView = ImageViewJson(false, 0), wire = ""),
        RequestToolsRecord(emptyList(), emptyList()),
        ModelRequestRecord(RequestPurpose.TURN, 1, 1, "sha256:", 0, 2),
        ModelBlockRecord(1, 0, BlockKind.TEXT),
        ToolCallRecord(1, 0, "c", name = "n", arguments = ""),
        ModelResponseRecord(1, ResponseStatus.COMPLETED, 0, usage = LoggedUsage(), durationMs = 0),
        ModelRetryRecord(1, 2, 0),
        RoundOutcomeRecord(1, RoundOutcomeKind.TOOL_RESULTS),
        MessageRecord(MessageOrigin.INPUT, LoggedMessage("user", LoggedText.Inline(""))),
        HistoryEditRecord(EditOp.STRIP_IMAGES, NodeId(0), reason = EditReason.TRIM),
        ToolStartedRecord("c", "n", source = DynamicToolSource.NATIVE_READ, readOnly = true),
        ToolResultRecord("c", "n", "", ok = true, durationMs = 0),
        QuestionAskedRecord(text = "?", choices = emptyList(), async = false),
        QuestionClosedRecord(1, QuestionClosedBy.PROCESS_ENDED),
        ApprovalDecidedRecord(state = ApprovalDecision.CANCELLED, by = DecidedBy.PROCESS_ENDED),
        LoopNoticeRecord(LoopNoticeKind.BUDGET_LOW, obj()),
        ObligationRecord("o", "a", RuntimeActionStatus.DECLARED, RuntimeCommitStatus.NOT_COMMITTED),
        TodoSetRecord(emptyList(), TodoReason.CLOSED_ON_SUCCESS),
        UsageRecordedRecord("p", "m", LoggedUsage(), 1),
        SubagentSpawnedRecord("c", label = "l", task = "t", callId = "k"),
        SubagentSettledRecord("c", SettledState.INTERRUPTED, usage = LoggedUsage()),
        SubagentDeliveredRecord(emptyList(), DeliveredVia.REPORT),
        FactRecord("app", "note", body = obj()),
        DeliveryQueuedRecord("k", "p", shown = "", title = "", forModel = ""),
        DeliveryClaimedRecord("k", "t"),
        DeliveryDoneRecord("k", "t", outcome = DeliveryOutcome.DROPPED),
    )
}
