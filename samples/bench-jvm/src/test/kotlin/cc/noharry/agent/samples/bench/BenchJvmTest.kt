package cc.noharry.agent.samples.bench

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BenchJvmTest {
    @Test
    fun executesScriptedMcpTurnAndWritesLogDb() {
        val methods = java.util.Collections.synchronizedList(mutableListOf<String>())
        val server = startLocalMcpServer(methods)
        val storageDir = Files.createTempDirectory("bench-jvm-test").toFile()
        try {
            val spec = parseBenchSpec(buildMockSpecJson(storageDir, server.address.port))
            val result = executeBenchSpec(spec)
            assertEquals("COMPLETED", result["status"]?.jsonPrimitive?.content)
            assertEquals("Temperature set to 22C.", result["finalResponse"]?.jsonPrimitive?.content)
            assertTrue("Expected tools/call in $methods; result=$result", "tools/call" in methods)
            assertTrue(File(storageDir, "log.db").isFile)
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
              "toolCalls": [{"id": "c0", "name": "search_tools", "arguments": {"query": "set_temp"}}],
              "inputTokens": 180,
              "cacheReadTokens": 0,
              "outputTokens": 16
            },
            {
              "toolCalls": [{"id": "c1", "name": "mcp__demo__set_temp", "arguments": {"c": 22}}],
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
