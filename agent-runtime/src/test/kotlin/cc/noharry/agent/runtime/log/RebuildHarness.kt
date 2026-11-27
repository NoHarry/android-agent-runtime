@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.records.ModelRequestCodec
import cc.noharry.agent.runtime.log.records.ModelRequestRecord
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import kotlin.concurrent.withLock

/**
 * A scripted model that keeps the canonical bytes of every request `complete` receives (`docs/design/log-as-source-detail.md`
 * 2.5): [script] answers the n-th request (from 0) by emitting its events, and may suspend to let a test act mid-stream.
 */
internal open class RecordingModel(
    private val script: suspend FlowCollector<ModelEvent>.(index: Int, request: ModelRequest) -> Unit,
) : ModelClient {
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe()

    private val lock = Any()
    private val sentRequests = ArrayList<ModelRequest>()

    /** The requests `complete` received, in order. */
    val sent: List<ModelRequest> get() = synchronized(lock) { sentRequests.toList() }

    override fun complete(request: ModelRequest): Flow<ModelEvent> {
        // A copy: the loop may go on adding to the list it sent.
        val index = synchronized(lock) {
            sentRequests += request.copy(messages = request.messages.toList(), tools = request.tools.toList())
            sentRequests.size - 1
        }
        return flow { script(index, request) }
    }
}

/**
 * `ProjectionScratchTest`'s check (`docs/design/log-as-source-detail.md` 10.1), run after every scenario of the suite: each
 * projection a runtime registers on its thread logs, a host's included, is, by encoded bytes, the same live, folded from
 * record 0 and restored from a snapshot at random seqs with the rest folded on top ([ProjectionTestHarness]); a host's
 * projection that keeps no snapshot is compared live and folded from record 0.
 */
internal object ProjectionScratch {
    /** Checks every projection [log] folds (the runtime's and a host's), which nothing appends to meanwhile. */
    @Suppress("UNCHECKED_CAST")
    fun check(log: ThreadLog) {
        val folded = log.lock.withLock { log.use().readable.projections }
        check(folded.containsAll(RuntimeLogs.THREAD_PROJECTIONS)) { "The log folds ${folded.map { it.id }}." }
        folded.forEach { projection ->
            ProjectionTestHarness.check(log, projection as Projection<Any>)
        }
        val records = log.all()
        log.store.hostProjectionsFor(log.threadId).forEach { host ->
            val live = log.read(host) { it }
            val fold = ProjectionFolder(log.threadId, listOf(host), log::readBlob).also { f -> records.forEach(f::apply) }
            assertEquals("${host.id}: live = fold from record 0", live, fold.state(host))
            if (host.delegate.encode(host.delegate.initial()) != null) {
                ProjectionTestHarness.check(log, host as Projection<Any>)
            }
        }
    }

    /** The host's projections every scenario's runtime registers, so each scenario checks them too. */
    val HOST: List<cc.noharry.agent.spi.LogProjection<*>> = listOf(FactLines(), RecordCounts, UsageLines)
}

/** A finish call with [response]. */
internal fun finish(response: String, id: String = "finish-${response.hashCode()}") =
    ModelEvent.ToolCall(id, "finish", """{"response":"$response","outcome":"success"}""")

/** Emits [events]. */
internal suspend fun FlowCollector<ModelEvent>.emitAll(vararg events: ModelEvent) = events.forEach { emit(it) }

/**
 * A scenario of the suite: a runtime on a storage root of its own on SQLite through JDBC, built by [configure] around
 * [model], its approvals expiring after [confirmationTimeoutMillis] when set; [check] proves every request the model got
 * rebuilds from the thread's log.
 */
internal class RebuildScenario(
    private val model: RecordingModel,
    private val confirmationTimeoutMillis: Long? = null,
    private val configure: AgentRuntimeBuilder.() -> AgentRuntimeBuilder = { this },
) {
    val root: File = Files.createTempDirectory("rebuild-").toFile()
    val storage = File(root, "storage")
    var runtime: AgentRuntime = build()
        private set

    private fun build(): AgentRuntime = (AgentRuntimeBuilder.create().model(model).storage(storage)
        .storageDriver(JdbcLogStorage.Factory()).apply { ProjectionScratch.HOST.forEach { projection(it, hostStream = true) } }
        .configure().build() as DefaultThreadRuntime).let { built ->
            if (confirmationTimeoutMillis == null) built
            else DefaultThreadRuntime(built.engine, built.coordination, confirmationTimeoutMillis = confirmationTimeoutMillis, logs = built.logs)
        }

    /**
     * The process dies as it is (4.3): its store stops without its close logic, nothing queued is committed, and
     * `writer.lock` is released; then a new runtime opens the root, whose log repair closes (4.1).
     */
    fun dieAndReopen() {
        (runtime as DefaultThreadRuntime).logs.logs.abandon()
        // Its turns end before the next runtime opens the root: the old stores they still write share its files.
        kotlinx.coroutines.runBlocking { runtime.closeAndJoin() }
        runtime = build()
    }

    /** Closes this runtime's storage and opens it again, as a host restarting cleanly. */
    suspend fun reopen() {
        runtime.closeAndJoin()
        runtime = build()
    }

    /** The thread's log in the runtime's store. */
    fun log(threadId: String): ThreadLog = checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open(threadId)) { "No log of $threadId." }

    /**
     * The thread's log holds a `model.request` for each request the model got, in order, and each rebuilds byte-equal to
     * it, with the digest the record holds: from the live log, then, the runtime closed, from the database read back by a
     * store of its own. At every `run.finished` the history keeps its invariant (2.3).
     */
    fun check(threadId: String) {
        val live = log(threadId)
        val expected = model.sent
        verify(live.all(), live.blobSource, expected)
        ProjectionScratch.check(live)
        kotlinx.coroutines.runBlocking { runtime.closeAndJoin() }
        ThreadLogs(storage.canonicalFile, JdbcLogStorage.Factory()).use { reopened ->
            val log = checkNotNull(reopened.open(threadId))
            verify(log.all(), log.blobSource, expected)
        }
    }

    private fun verify(records: List<LogRecord>, blobs: cc.noharry.agent.runtime.log.records.BlobSource, expected: List<ModelRequest>) {
        val rebuilt = RequestRebuild.rebuildAll(records, blobs)
        assertEquals("the log's requests", expected.size, rebuilt.size)
        expected.forEachIndexed { index, sent ->
            val (record, request) = rebuilt[index]
            val payload = ModelRequestRecord.decode(record, blobs)
            val single = RequestRebuild.rebuild(records, record.seq, blobs)
            assertEquals("request $index (seq ${record.seq}, ${payload.purpose})", text(sent), text(request))
            assertEquals("request $index rebuilt alone", text(sent), text(single))
            assertEquals("request $index digest", ModelRequestCodec.digest(sent), payload.digest)
        }
        assertEquals(emptyList<Long>(), RequestRebuild.mismatches(records, blobs))
        val folder = ProjectionFolder(null, listOf(HistoryProjection), blobs::blob)
        records.forEach { record ->
            folder.apply(record)
            if (record.recordType == RecordType.RUN_FINISHED) SurfaceInvariant.check(folder.state(HistoryProjection).nodes)
        }
    }

    /** The purposes of the thread's requests, in order. */
    fun purposes(threadId: String): List<RequestPurpose> {
        val log = log(threadId)
        return RequestRebuild.rebuildAll(log.all(), log.blobSource).map { ModelRequestRecord.decode(it.first, log.blobSource).purpose }
    }

    private fun text(request: ModelRequest) = String(ModelRequestCodec.canonical(request), Charsets.UTF_8)
}
