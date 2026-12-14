@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.TurnStatus
import cc.noharry.agent.model.AnthropicModelClient
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.records.ModelResponseRecord
import cc.noharry.agent.runtime.log.records.ModelRetryRecord
import cc.noharry.agent.runtime.log.records.ResponseStatus
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cancelling a turn mid-HTTP must log CANCELLED without false PROVIDER_TRANSPORT_FAILED or model.retry records. */
class MidHttpCancellationLogTest {
    @Test
    fun cancelledHttpStreamLogsNeitherTransportFailureNorRetry() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val transport = object : HttpTransport {
            override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
                emit(HttpEvent.Response(200))
                started.complete(Unit)
                try { awaitCancellation() } catch (_: CancellationException) { throw IOException("Canceled") }
            }
            override suspend fun execute(request: HttpRequest): HttpResponse = error("streaming only")
        }
        val client = AnthropicModelClient(
            { "unit-test-key" },
            model = "claude-sonnet",
            baseUrl = "https://provider.test",
            stream = true,
            transport = transport,
        )
        assertCancelledTurnHasNoTransportFailureOrRetry(client, started)
    }

    @Test
    fun cancelledModelClientThrowingTransportFailureLogsCancelledAndNeverRetries() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val client = object : ModelClient {
            override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.serialized()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } catch (_: CancellationException) {
                    throw ModelClientException(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED, recoverable = true, message = "Canceled")
                }
            }
        }
        assertCancelledTurnHasNoTransportFailureOrRetry(client, started)
    }

    private suspend fun assertCancelledTurnHasNoTransportFailureOrRetry(
        client: ModelClient,
        started: CompletableDeferred<Unit>,
    ) {
        val root: File = Files.createTempDirectory("mid-http-cancel").toFile()
        try {
            val runtime = AgentRuntimeBuilder.create()
                .model(client)
                .modelRetry(maxAttempts = 3, initialBackoffMillis = 250L, maxBackoffMillis = 250L)
                .storage(root)
                .build()
            val thread = runtime.startThread()
            coroutineScope {
                val turn = async(Dispatchers.IO) { thread.run("hi") }
                started.await()
                turn.cancel()
                runCatching { turn.await() }
            }
            runtime.closeAndJoin()

            ThreadLogs(root.canonicalFile, JdbcLogStorage.Factory()).use { reopened ->
                val records = checkNotNull(reopened.open(thread.id)).all()
                val responses = records.mapNotNull { it.payload() as? ModelResponseRecord }
                val retries = records.mapNotNull { it.payload() as? ModelRetryRecord }
                val finished = records.mapNotNull { it.payload() as? RunFinishedRecord }.single()
                assertEquals(listOf(ResponseStatus.CANCELLED), responses.map { it.status })
                assertTrue("must not log model.retry on cancel, got $retries", retries.isEmpty())
                assertEquals(TurnStatus.INTERRUPTED, finished.status)
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
