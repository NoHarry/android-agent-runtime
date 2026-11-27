package cc.noharry.agent.runtime
import cc.noharry.agent.kernel.core.tools.BackendToolClassification
import cc.noharry.agent.kernel.core.tools.MEMORY_HINT_ACTIVATION_SOURCE
import cc.noharry.agent.kernel.core.tools.McpToolRef
import cc.noharry.agent.kernel.core.tools.SESSION_INHERITED_ACTIVATION_SOURCE
import cc.noharry.agent.kernel.core.tools.ToolActivationMetadata
import cc.noharry.agent.kernel.core.tools.ToolActivationStore
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.ProjectionTestHarness
import cc.noharry.agent.runtime.log.RuntimeLogs
import cc.noharry.agent.runtime.log.SpanRef
import cc.noharry.agent.runtime.log.TurnLog
import cc.noharry.agent.runtime.log.projections.ActivationProjection
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import cc.noharry.agent.runtime.log.records.create
import cc.noharry.agent.runtime.log.store.MemoryLogStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolActivationStoreTest {
    @Test
    fun activationRecordsAreScopedByRunIdAndCarrySchema() {
        val store = ToolActivationStore { 123L }
        val tool = toolRef("set_temperature")

        store.recordCatalog("run-a", listOf(tool))
        store.activate(
            runId = "run-a",
            tool = tool,
            schemaJson = """{"type":"object"}""",
        )

        val activated = store.activated("run-a").single()
        assertEquals(qualifiedMcpTool("set_temperature"), activated.toolName)
        assertEquals("""{"type":"object"}""", activated.schemaJson)
        assertEquals(123L, activated.metadata.activatedAtEpochMillis)
        assertTrue(store.activated("run-b").isEmpty())
    }

    @Test
    fun knownInactiveClassificationUsesInjectedBackendName() {
        val store = ToolActivationStore()

        store.recordCatalog("run-a", listOf(toolRef("read_file")))

        val classification = store.classify(
            runId = "run-a",
            requestedModelToolName = qualifiedMcpTool("read_file"),
        )

        assertEquals(
            BackendToolClassification.KnownInactive(
                toolName = qualifiedMcpTool("read_file"),
                schemaPath = "/mcp/tools/${qualifiedMcpTool("read_file")}/schema.json",
            ),
            classification,
        )
    }

    @Test
    fun activatedToolsKeepFirstActivationOrderForPrefixCaching() {
        val store = ToolActivationStore()

        store.activate("run-a", toolRef("zeta"), """{"type":"object"}""")
        store.activate("run-a", toolRef("alpha"), """{"type":"object"}""")

        assertEquals(
            listOf(qualifiedMcpTool("zeta"), qualifiedMcpTool("alpha")),
            store.activated("run-a").map { it.toolName },
        )
    }

    @Test
    fun inactiveClassificationDoesNotReinjectActiveBackendNames() {
        val store = ToolActivationStore()
        val alpha = toolRef("alpha")
        store.recordCatalog("run-a", listOf(alpha, toolRef("cap_alpha")))
        store.activate("run-a", alpha, """{"type":"object"}""")

        val classification = store.classify(
            runId = "run-a",
            requestedModelToolName = qualifiedMcpTool("cap_alpha"),
        )

        assertEquals(
            BackendToolClassification.KnownInactive(
                toolName = qualifiedMcpTool("cap_alpha"),
                schemaPath = "/mcp/tools/${qualifiedMcpTool("cap_alpha")}/schema.json",
            ),
            classification,
        )
    }

    @Test
    fun clearRemovesRunActivationState() {
        val store = ToolActivationStore()
        store.activate("run-a", toolRef("set_temperature"), """{"type":"object"}""")

        store.clear("run-a")

        assertTrue(store.activated("run-a").isEmpty())
        assertEquals(
            BackendToolClassification.UnsupportedNativeFallback,
            store.classify("run-a", "set_temperature"),
        )
    }

    @Test
    fun memoryHintActivationsAreNotInheritedAcrossSessionRuns() {
        val session = Session()
        session.run("run-a") {
            session.store.activate(
                runId = "run-a",
                tool = toolRef("set_temperature"),
                schemaJson = """{"type":"object"}""",
                metadata = ToolActivationMetadata(source = MEMORY_HINT_ACTIVATION_SOURCE),
            )
        }
        session.start("run-b")

        assertTrue(session.store.activated("run-b").isEmpty())
        session.check()
    }

    @Test
    fun inheritedSessionActivationsCarryInheritedProvenance() {
        val session = Session()
        session.run("run-a") { session.store.activate("run-a", toolRef("set_temperature"), """{"type":"object"}""") }
        session.start("run-b")

        val inherited = session.store.activated("run-b").single()
        assertEquals(SESSION_INHERITED_ACTIVATION_SOURCE, inherited.metadata.source)
        assertEquals("""{"type":"object"}""", inherited.schemaJson)
        session.check()
    }

    @Test
    fun anInheritedToolTakesItsDescriptorFromTheRunsCatalog() {
        val session = Session()
        session.run("run-a") { session.store.activate("run-a", toolRef("set_temperature"), """{"type":"object"}""") }
        session.start("run-b")
        assertEquals(qualifiedMcpTool("set_temperature"), session.store.activated("run-b").single().originalToolName)

        session.store.recordCatalog("run-b", listOf(toolRef("set_temperature")))

        val described = session.store.activated("run-b").single()
        assertEquals("set_temperature", described.originalToolName)
        assertEquals(TEST_MCP_SERVER_ID, described.serverId)
        assertEquals(mcpTool("set_temperature").description, described.description)
    }

    @Test
    fun laterRunsKeepEarlierToolsInPlaceAndAppendNewOnes() {
        val session = Session()
        session.run("run-a") {
            session.store.activate("run-a", toolRef("set_temperature"), """{"type":"object"}""")
            session.store.activate("run-a", toolRef("set_fan"), """{"type":"object"}""")
        }
        session.start("run-b")
        session.store.activate("run-b", toolRef("set_fan"), """{"type":"object"}""")
        session.store.activate("run-b", toolRef("play_music"), """{"type":"object"}""")

        assertEquals(
            listOf("set_temperature", "set_fan", "play_music").map(::qualifiedMcpTool),
            session.store.activated("run-b").map { it.toolName },
        )
        session.check()
    }

    @Test
    fun inheritedToolsMissingFromTheCatalogAreUnavailableAndComeBackInPlace() {
        val session = Session()
        session.run("run-a") {
            session.store.activate("run-a", toolRef("set_temperature"), """{"type":"object"}""")
            session.store.activate("run-a", toolRef("play_music"), """{"type":"object"}""")
        }

        // set_temperature's provider is off for run-b: it cannot be called there, and is refused as unavailable.
        session.run("run-b") {
            session.store.recordCatalog("run-b", listOf(toolRef("play_music")))
            session.store.markUnavailableOutside("run-b", setOf(qualifiedMcpTool("play_music")))
            assertEquals(listOf(qualifiedMcpTool("play_music")), session.store.activated("run-b").map { it.toolName })
            assertEquals(BackendToolClassification.Unavailable(qualifiedMcpTool("set_temperature")),
                session.store.classify("run-b", qualifiedMcpTool("set_temperature")))
        }

        // The provider is back for run-c: the tool is there again, where it was.
        session.start("run-c")
        session.store.markUnavailableOutside("run-c", setOf("set_temperature", "play_music").mapTo(hashSetOf(), ::qualifiedMcpTool))
        assertEquals(listOf("set_temperature", "play_music").map(::qualifiedMcpTool), session.store.activated("run-c").map { it.toolName })
        session.check()
    }

    @Test
    fun withNoProviderAtAllEveryInheritedToolIsUnavailable() {
        val session = Session()
        session.run("run-a") { session.store.activate("run-a", toolRef("set_temperature"), """{"type":"object"}""") }
        session.start("run-b")

        session.store.markUnavailableOutside("run-b", emptySet())

        assertTrue(session.store.activated("run-b").isEmpty())
        assertEquals(BackendToolClassification.Unavailable(qualifiedMcpTool("set_temperature")),
            session.store.classify("run-b", qualifiedMcpTool("set_temperature")))
    }

    @Test
    fun shownToolsAreCarriedAgainOnlyInARunThatInheritsButAreUnavailableInAnyRun() {
        val store = ToolActivationStore()
        val shown = listOf("set_temperature", "play_music").map(::qualifiedMcpTool)
        // Nothing to inherit (the last run carried neither): the conversation still shows both, one provider is there.
        store.inherit("run-a", emptyList())
        store.restoreShown("run-a", shown, listOf(toolRef("play_music")))
        assertEquals(listOf(qualifiedMcpTool("play_music")), store.activated("run-a").map { it.toolName })
        assertEquals(SESSION_INHERITED_ACTIVATION_SOURCE, store.activated("run-a").single().metadata.source)
        assertEquals(BackendToolClassification.Unavailable(qualifiedMcpTool("set_temperature")),
            store.classify("run-a", qualifiedMcpTool("set_temperature")))

        store.restoreShown("run-b", shown, listOf(toolRef("play_music")))
        assertTrue(store.activated("run-b").isEmpty())
        assertEquals(BackendToolClassification.Unavailable(qualifiedMcpTool("set_temperature")),
            store.classify("run-b", qualifiedMcpTool("set_temperature")))
    }

    @Test
    fun sessionPastItsCapKeepsTheNewestHalf() {
        val session = Session()
        val first = (0 until ActivationProjection.MAX_INHERITED).map { "tool_$it" }
        session.run("run-a") { first.forEach { session.store.activate("run-a", toolRef(it), """{"type":"object"}""") } }
        session.run("run-b") {
            assertEquals(ActivationProjection.MAX_INHERITED, session.store.activated("run-b").size)
            session.store.activate("run-b", toolRef("e"), """{"type":"object"}""")
        }
        session.start("run-c")
        assertEquals(
            (first + "e").takeLast(ActivationProjection.MAX_INHERITED / 2).map(::qualifiedMcpTool),
            session.store.activated("run-c").map { it.toolName },
        )
        session.check()
    }

    @Test
    fun anInheritedToolTakesTheSchemaItsProviderHasNowAndLogsTheChange() {
        val session = Session()
        session.run("run-a") { session.store.activate("run-a", toolRef("set_temperature"), """{"type":"object"}""") }
        val updated = toolRef("set_temperature", """{"type":"object","properties":{"zone":{"type":"string"}}}""")
        session.run("run-b") {
            session.store.recordCatalog("run-b", listOf(updated))
            assertEquals(updated.descriptor.inputSchemaJson, session.store.activated("run-b").single().schemaJson)
        }
        session.start("run-c")
        assertEquals("the log carries the new schema on", updated.descriptor.inputSchemaJson, session.store.activated("run-c").single().schemaJson)
        // The same schema written otherwise is not a change: the tool keeps the text it was offered with.
        session.store.recordCatalog("run-c", listOf(toolRef("set_temperature", """{ "type" : "object", "properties" : {"zone":{"type":"string"}} }""")))
        assertEquals(updated.descriptor.inputSchemaJson, session.store.activated("run-c").single().schemaJson)
        session.check()
    }

    @Test
    fun aRunThatEndsWithoutPassingItsToolsOnLeavesTheThreadsOwn() {
        val session = Session()
        session.run("run-a") { session.store.activate("run-a", toolRef("set_temperature"), """{"type":"object"}""") }
        // Cut before it inherited, then one cut after it did: neither ended with its result.
        session.start("run-b", inherit = false)
        session.end("run-b")
        session.start("run-c")
        session.store.activate("run-c", toolRef("set_fan"), """{"type":"object"}""")
        session.end("run-c", result = false)

        assertEquals(listOf(qualifiedMcpTool("set_temperature")), session.inherited())
        session.check()
    }

    /**
     * P2 against 0.5's session cache ([ZeroFiveToolActivationStore]), on random sequences of runs: some cut before they
     * inherit, some ending without their result, with tools activated, found by memory hints, set aside as unavailable,
     * past the cap; after every step each run carries the same tools, in the same order, with the same source and schema.
     */
    @Test
    fun inheritanceIsZeroFivesSessionCacheOnRandomRuns() {
        repeat(SEQUENCES) { seed ->
            val random = kotlin.random.Random(seed)
            val zeroFive = ZeroFiveToolActivationStore(maxSessionTools = ActivationProjection.MAX_INHERITED)
            val session = Session()
            val pool = (0 until if (random.nextBoolean()) 8 else 80).map { "tool_$it" }
            fun same(runId: String, step: String) = assertEquals(
                "seed $seed, $runId, $step",
                zeroFive.activated(runId).map { Triple(it.toolName, it.metadata.source, it.schemaJson) },
                session.store.activated(runId).map { Triple(it.toolName, it.metadata.source, it.schemaJson) },
            )
            repeat(RUNS) { index ->
                val runId = "run-$index"
                val admitted = random.nextInt(5) > 0
                session.start(runId, inherit = admitted)
                if (admitted) zeroFive.inheritSessionActivations(runId, "session-a")
                same(runId, "inherited")
                if (admitted) repeat(random.nextInt(if (pool.size > 10) 90 else 6)) { step ->
                    randomStep(random, pool, runId, listOf(zeroFive::applyStep, session.store::applyStep))
                    same(runId, "step $step")
                }
                val result = random.nextInt(4) > 0
                if (admitted && result) zeroFive.snapshotSessionActivations(runId, "session-a")
                zeroFive.clear(runId)
                session.end(runId, result)
            }
            session.start("verify")
            zeroFive.inheritSessionActivations("verify", "session-a")
            same("verify", "the thread's tools at the end")
            session.check()
        }
    }

    @Test
    fun explicitSchemaReadCannotEraseMemorySuppliedProvenance() {
        val session = Session()
        val tool = toolRef("set_temperature")
        session.run("run-a") {
            session.store.activate(
                runId = "run-a",
                tool = tool,
                schemaJson = """{"type":"object"}""",
                metadata = ToolActivationMetadata(source = MEMORY_HINT_ACTIVATION_SOURCE),
            )
            session.store.activate("run-a", tool, """{"type":"object","title":"refreshed"}""")

            val refreshed = session.store.activated("run-a").single()
            assertTrue(refreshed.metadata.suppliedByMemory)
            assertTrue(refreshed.metadata.source != MEMORY_HINT_ACTIVATION_SOURCE)
        }
        session.start("run-b")
        assertTrue(session.store.activated("run-b").isEmpty())
        session.check()
    }

}

/**
 * A thread's runs as the runtime makes them (P2): each writes its span of the thread's log, which records its tools as
 * they change, and a run that inherits starts with what P2 says the thread's last run carried.
 */
private class Session(val store: ToolActivationStore = ToolActivationStore()) {
    private val logs = RuntimeLogs.open(null, MemoryLogStorage.Factory())
    private val log = logs.logs.create(
        "session-a", ThreadCreatedRecord("session-a", 0L, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK)),
    )
    private val spans = HashMap<String, TurnLog>()

    /** Run [runId] starts; it inherits its thread's tools unless [inherit] is false. */
    fun start(runId: String, inherit: Boolean = true) {
        val span = TurnLog(log, SpanRef(runId, runId))
        span.append(RunStartedRecord(RunKind.MODEL, attempt = 1, approvalPolicy = ApprovalPolicy.ASK, ledgerSalt = span.ledgerSalt))
        store.listen(runId) { activated, unavailable -> span.activations(activated, unavailable) }
        spans[runId] = span
        if (inherit) store.inherit(runId, log.read(ActivationProjection) { it.inherited }.mapNotNull { it.inherited(span.blobs) })
    }

    /** Run [runId] runs [block], then ends with its result, which passes its tools on when it inherited. */
    fun run(runId: String, block: () -> Unit) {
        start(runId)
        block()
        end(runId)
    }

    /**
     * Run [runId] ends (`run.finished`): with its result when [result] (where the runtime passes on the tools of a run
     * that inherited, `tools.activation` `inheritable`), else cut or failed outside that path.
     */
    fun end(runId: String, result: Boolean = true) {
        val span = checkNotNull(spans.remove(runId))
        if (result && store.inherited(runId)) span.toolsInheritable()
        span.close(TurnStatus.COMPLETED, "", null)
        store.listen(runId, null)
        store.clear(runId)
    }

    /** The names P2 says the thread's next inheriting run starts with. */
    fun inherited(): List<String> = log.read(ActivationProjection) { state -> state.inherited.map { it.name } }

    /** P2 folds to the same state live, from record 0 and from snapshots. */
    fun check() = ProjectionTestHarness.check(log, ActivationProjection)
}

/** One random step of a run, applied alike to each of [stores]. */
private fun randomStep(random: kotlin.random.Random, pool: List<String>, runId: String, stores: List<(String, Step) -> Unit>) {
    val step = when (random.nextInt(4)) {
        0 -> Step.MarkUnavailable(pool.shuffled(random).take(random.nextInt(3)).map(::qualifiedMcpTool))
        1 -> Step.Catalog(pool.shuffled(random).take(random.nextInt(pool.size + 1)).mapTo(hashSetOf(), ::qualifiedMcpTool))
        else -> Step.Activate(pool[random.nextInt(pool.size)], memory = random.nextInt(4) == 0)
    }
    stores.forEach { it(runId, step) }
}

private sealed interface Step {
    data class Activate(val name: String, val memory: Boolean) : Step
    data class MarkUnavailable(val names: List<String>) : Step
    data class Catalog(val names: Set<String>) : Step
}

private fun ToolActivationStore.applyStep(runId: String, step: Step) = when (step) {
    is Step.Activate -> activate(runId, toolRef(step.name), """{"type":"object"}""", stepMetadata(step))
    is Step.MarkUnavailable -> markUnavailable(runId, step.names)
    is Step.Catalog -> markUnavailableOutside(runId, step.names)
}

private fun ZeroFiveToolActivationStore.applyStep(runId: String, step: Step) = when (step) {
    is Step.Activate -> activate(runId, toolRef(step.name), """{"type":"object"}""", stepMetadata(step))
    is Step.MarkUnavailable -> markUnavailable(runId, step.names)
    is Step.Catalog -> markUnavailableOutside(runId, step.names)
}

private fun stepMetadata(step: Step.Activate) =
    if (step.memory) ToolActivationMetadata(source = MEMORY_HINT_ACTIVATION_SOURCE) else ToolActivationMetadata()

private const val SEQUENCES = 200
private const val RUNS = 8

private fun toolRef(name: String, schema: String = """{"type":"object"}"""): McpToolRef =
    McpToolRef(
        provider = LoopMcpProvider(),
        serverId = TEST_MCP_SERVER_ID,
        normalizedServerId = TEST_MCP_SERVER_ID,
        originalToolName = name,
        normalizedToolName = name,
        qualifiedName = qualifiedMcpTool(name),
        descriptor = mcpTool(name).copy(inputSchemaJson = schema),
    )
