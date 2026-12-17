@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.samples.bench

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.session.TurnResult
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import cc.noharry.agent.spi.reliability.RuntimeCompletionSummary
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BenchJvmTest {
    @Test
    fun loopbackOllamaOnlyUsesExplicitCredentials() = runBlocking {
        val requests = mutableListOf<HttpRequest>()
        val http = object : HttpTransport {
            override fun stream(request: HttpRequest) = error("Expected buffered request")
            override suspend fun execute(request: HttpRequest): HttpResponse {
                requests += request
                val body = """{"choices":[{"message":{"role":"assistant","content":"ok"}}]}"""
                return HttpResponse(200, body = body.toByteArray())
            }
        }
        val env = mapOf("AGENT_API_KEY" to "ambient", "OLLAMA_API_KEY" to "cloud", "LOCAL_KEY" to "explicit")
        val spec = parseBenchSpec("""{"storageDir":".","protocol":"ollama","stream":false}""")
        assertEquals(null, spec.apiKeyEnv)
        val input = ModelRequest(listOf(ModelMessage("user", "ping")))
        createModelClient(spec, http, env::get).complete(input).toList()
        val request = requests.single()
        assertEquals("http://127.0.0.1:11434/v1/chat/completions", request.url)
        assertFalse(request.headers.keys.any { it.equals("Authorization", true) || it.equals("x-api-key", true) })
        assertFalse(request.headers.values.any { "ambient" in it })
        createModelClient(spec.copy(apiKeyEnv = "LOCAL_KEY"), http, env::get).complete(input).toList()
        assertEquals("Bearer explicit", requests.last().headers["Authorization"])
    }

    @Test
    fun specDiagnosticsOmitHeadersAndUrlSecrets() {
        val server = McpServerSpec("demo", "https://user:passcode@example.org/mcp?k=query-secret", mapOf("X-Token" to "header-secret"))
        val spec = BenchSpec(".", baseUrl = "https://user:passcode@example.org/?key=model-secret", mcpServers = listOf(server))
        for (text in listOf(server.toString(), spec.toString())) {
            assertTrue("redacted" in text)
            for (secret in listOf("user", "passcode", "query-secret", "header-secret", "model-secret")) assertFalse(secret in text)
        }
    }

    @Test
    fun invalidApprovalPolicyCannotEnableTools() {
        fun parse(policy: String) = parseBenchSpec("""{"storageDir":".","approvalPolicy":$policy}""").approvalPolicy
        for (bad in listOf("\"deny_al\"", "\"\"", "null", "true")) {
            assertThrows(IllegalArgumentException::class.java) { parse(bad) }
        }
        assertEquals(ApprovalPolicy.DENY_ALL, parse("\"deny_all\""))
        assertEquals(ApprovalPolicy.APPROVE_ALL, parse("\"approve_all\""))
    }

    @Test
    fun everyTurnMustCompleteAndSucceed() {
        val turn = TurnResult(TurnId("one"), TurnStatus.COMPLETED, "", emptyList())
        val success = turn.copy(completion = RuntimeCompletionSummary(RuntimeCompletionOutcome.SUCCEEDED))
        val partial = turn.copy(completion = RuntimeCompletionSummary(RuntimeCompletionOutcome.PARTIAL))
        val failed = success.copy(status = TurnStatus.FAILED)
        for (turns in listOf(emptyList(), listOf(turn), listOf(partial, success), listOf(failed, success))) {
            val result = buildResultJson("session-1", File("."), turns, 1)
            assertEquals(false, result.getValue("ok").jsonPrimitive.boolean)
            val outcomes = result.getValue("turns").jsonArray.map { it.jsonObject.getValue("completionOutcome").jsonPrimitive.content }
            assertEquals(turns.map { it.completion?.outcome?.name ?: "UNKNOWN" }, outcomes)
        }
    }

    @Test
    fun executesScriptedMcpTurnAndWritesFlogWithMetricsExportV1() {
        val methods = java.util.Collections.synchronizedList(mutableListOf<String>())
        val server = startLocalMcpServer(methods)
        val storageDir = Files.createTempDirectory("bench-jvm-test").toFile()
        try {
            val spec = parseBenchSpec(buildMockSpecJson(storageDir, server.address.port))
            val result = executeBenchSpec(spec)
            assertEquals(true, result.getValue("ok").jsonPrimitive.boolean)
            assertEquals("SUCCEEDED", result.getValue("completionOutcome").jsonPrimitive.content)
            assertEquals("COMPLETED", result["status"]?.jsonPrimitive?.content)
            assertEquals("Temperature set to 22C.", result["finalResponse"]?.jsonPrimitive?.content)
            assertTrue("Expected tools/call in $methods; result=$result", "tools/call" in methods)
            val flogPath = result.getValue("flogPath").jsonPrimitive.content
            assertTrue("Expected .flog file at $flogPath", File(flogPath).isFile)
            val metrics = result.getValue("metrics").jsonObject
            assertEquals("metrics-export.v1", metrics.getValue("schemaVersion").jsonPrimitive.content)
            val totals = metrics.getValue("totals").jsonObject
            assertEquals(2, totals.getValue("modelRounds").jsonPrimitive.int)
            assertEquals(1, totals.getValue("toolCallCount").jsonPrimitive.int)
            assertTrue(totals.getValue("totalTokens").jsonPrimitive.int > 0)
        } finally {
            server.stop(0)
            storageDir.deleteRecursively()
        }
    }

    private fun startLocalMcpServer(methods: MutableList<String>): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/mcp") { ex ->
            val body = ex.requestBody.bufferedReader().readText()
            val req = Json.parseToJsonElement(body).jsonObject
            val id = req["id"]?.toString()
            val method = req["method"]?.jsonPrimitive?.content.orEmpty()
            methods += method
            if (id == null) {
                ex.sendResponseHeaders(202, -1)
                ex.close()
                return@createContext
            }
            val reply = when (method) {
                "initialize" -> """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"test","version":"1.0"}}}"""
                "tools/list" -> """{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"set_temp","description":"Set temperature","inputSchema":{"type":"object","properties":{"c":{"type":"integer"}}}}]}}"""
                "tools/call" -> """{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"{\"ok\":true,\"c\":22}"}]}}"""
                else -> """{"jsonrpc":"2.0","id":$id,"result":{}}"""
            }
            val bytes = reply.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        return server
    }

    private fun buildMockSpecJson(storageDir: File, port: Int): String = """
        {
          "storageDir": "${storageDir.absolutePath.replace("\\", "\\\\")}",
          "protocol": "mock",
          "model": "mock-m1",
          "backendTools": "direct",
          "mcpServers": [{"id": "demo", "url": "http://127.0.0.1:$port/mcp"}],
          "turns": ["Set temp to 22"],
          "mockScript": [
            {
              "toolCalls": [{"id": "c1", "name": "set_temp", "arguments": {"c": 22}}],
              "inputTokens": 240,
              "cacheReadTokens": 0,
              "outputTokens": 20
            },
            {
              "text": "Temperature set to 22C.",
              "inputTokens": 300,
              "cacheReadTokens": 200,
              "outputTokens": 18
            }
          ]
        }
    """.trimIndent()
}
