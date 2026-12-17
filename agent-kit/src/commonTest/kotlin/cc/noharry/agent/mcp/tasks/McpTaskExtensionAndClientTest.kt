package cc.noharry.agent.mcp.tasks

import cc.noharry.agent.mcp.McpClient
import cc.noharry.agent.mcp.McpProtocolMode
import cc.noharry.agent.mcp.McpServerDiscovery
import cc.noharry.agent.mcp.McpServerNotification
import cc.noharry.agent.mcp.RecordingStreamTransport
import cc.noharry.agent.mcp.jsonBody
import cc.noharry.agent.mcp.jsonEvents
import cc.noharry.agent.mcp.rpcId
import cc.noharry.agent.mcp.rpcMethod
import cc.noharry.agent.mcp.sseChunkEvents
import cc.noharry.agent.mcp.statusEvents
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class McpTaskExtensionAndClientTest {
    @Test
    fun supportsTasksDetectsModernExtensionsLegacyTasksAndDisabledFlags() {
        val modern = discoveryWith(
            """{"extensions":{"io.modelcontextprotocol/tasks":{"list":{},"cancel":{},"requests":{"tools":{"call":{}}}}}}""",
        )
        assertTrue(McpTaskExtension.supportsTasks(modern))
        assertTrue(McpTaskExtension.supportsList(modern))
        assertTrue(McpTaskExtension.supportsCancel(modern))
        assertTrue(McpTaskExtension.supportsTaskAugmentedToolCalls(modern))

        val legacy = discoveryWith("""{"tasks":{"list":{},"cancel":false}}""")
        assertTrue(McpTaskExtension.supportsTasks(legacy))
        assertTrue(McpTaskExtension.supportsList(legacy))
        assertFalse(McpTaskExtension.supportsCancel(legacy))
        assertFalse(McpTaskExtension.supportsTaskAugmentedToolCalls(legacy))

        val disabled = discoveryWith("""{"extensions":{"io.modelcontextprotocol/tasks":{"enabled":false}}}""")
        assertFalse(McpTaskExtension.supportsTasks(disabled))
        assertFalse(McpTaskExtension.supportsTasks(discoveryWith("""{"tools":{}}""")))

        val clientCaps = McpTaskExtension.clientCapabilities(list = true, cancel = false, toolCalls = true)
        val advertised = McpServerDiscovery(protocolVersion = "2026-07-28", capabilities = clientCaps)
        assertTrue(McpTaskExtension.supportsTasks(advertised))
        assertTrue(McpTaskExtension.supportsList(advertised))
        assertFalse(McpTaskExtension.supportsCancel(advertised))
        assertTrue(McpTaskExtension.supportsTaskAugmentedToolCalls(advertised))
    }

    @Test
    fun getTaskStrictlyMapsAllFiveStatusesAndMetadataFields() = runTest {
        val cases = listOf(
            "working" to McpTaskStatus.WORKING,
            "input_required" to McpTaskStatus.INPUT_REQUIRED,
            "completed" to McpTaskStatus.COMPLETED,
            "failed" to McpTaskStatus.FAILED,
            "cancelled" to McpTaskStatus.CANCELLED,
        )
        for ((wire, expected) in cases) {
            val rpc = McpTaskRpcTransport { method, params ->
                assertEquals(McpTaskExtension.METHOD_TASKS_GET, method)
                assertEquals("task-$wire", params["taskId"]!!.jsonPrimitive.content)
                jsonObj(
                    """{
                      "taskId":"task-$wire",
                      "status":"$wire",
                      "statusMessage":"state=$wire",
                      "createdAt":"2026-12-14T06:00:00Z",
                      "lastUpdatedAt":"2026-12-14T06:05:30.250+00:00",
                      "ttl":120000,
                      "pollInterval":1500
                    }""",
                )
            }
            val desc = McpTaskClient("srv-1", rpc).getTask("task-$wire")
            assertEquals("task-$wire", desc.taskId)
            assertEquals("srv-1", desc.serverId)
            assertEquals(expected, desc.status)
            assertEquals("state=$wire", desc.statusMessage)
            assertEquals(Instant.parse("2026-12-14T06:00:00Z").toEpochMilliseconds(), desc.createdAtMillis)
            assertEquals(Instant.parse("2026-12-14T06:05:30.250Z").toEpochMilliseconds(), desc.lastUpdatedAtMillis)
            assertEquals(120_000L, desc.ttlMillis)
            assertEquals(1_500L, desc.pollIntervalMillis)
        }
    }

    @Test
    fun getTaskRejectsInvalidStatusTimestampAndMismatchedTaskId() = runTest {
        val invalidStatusRpc = McpTaskRpcTransport { _, _ -> jsonObj("""{"taskId":"t-1","status":"bogus"}""") }
        assertFailsWith<McpTaskProtocolException> { McpTaskClient("srv", invalidStatusRpc).getTask("t-1") }

        val badTimestampRpc = McpTaskRpcTransport { _, _ ->
            jsonObj("""{"taskId":"t-1","status":"working","createdAt":"not-an-iso-date"}""")
        }
        assertFailsWith<McpTaskProtocolException> { McpTaskClient("srv", badTimestampRpc).getTask("t-1") }

        val wrongIdRpc = McpTaskRpcTransport { _, _ -> jsonObj("""{"taskId":"other","status":"working"}""") }
        assertFailsWith<McpTaskProtocolException> { McpTaskClient("srv", wrongIdRpc).getTask("t-1") }

        val negativeTtlRpc = McpTaskRpcTransport { _, _ ->
            jsonObj("""{"taskId":"t-1","status":"working","ttl":-5}""")
        }
        assertFailsWith<McpTaskProtocolException> { McpTaskClient("srv", negativeTtlRpc).getTask("t-1") }
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun getTaskResultReturnsRawPayloadAndParsesMultimodalToolOutput() = runTest {
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val b64 = Base64.encode(pngBytes)
        val rpc = McpTaskRpcTransport { method, params ->
            assertEquals(McpTaskExtension.METHOD_TASKS_RESULT, method)
            assertEquals("t-99", params["taskId"]!!.jsonPrimitive.content)
            jsonObj(
                """{
                  "isError":false,
                  "content":[
                    {"type":"text","text":"Report ready"},
                    {"type":"image","mimeType":"image/png","data":"$b64"}
                  ],
                  "structuredContent":{"rows":42},
                  "_meta":{"io.modelcontextprotocol/related-task":{"taskId":"t-99"}}
                }""",
            )
        }
        val client = McpTaskClient("analytics", rpc)
        val raw = client.getTaskResult("t-99")
        assertEquals("42", raw["structuredContent"]!!.jsonObject["rows"]!!.jsonPrimitive.content)

        val parsed = client.getTaskToolCallOutput("t-99", toolName = "run_report")
        assertFalse(parsed.isError)
        assertEquals(2, parsed.content.size)
        assertEquals(1, parsed.images.size)
        assertEquals("image/png", parsed.images.first().mediaType)
        assertFalse(parsed.sanitizedResultJson.contains(b64))
        assertNotNull(parsed.meta)
    }

    @Test
    fun listTasksSupportsMultiPagePaginationAndGuardsAgainstCyclesAndOverflow() = runTest {
        val pages = mutableListOf<String?>()
        val rpc = McpTaskRpcTransport { method, params ->
            assertEquals(McpTaskExtension.METHOD_TASKS_LIST, method)
            val cursor = params["cursor"]?.jsonPrimitive?.content
            pages += cursor
            when (cursor) {
                null -> jsonObj("""{"tasks":[{"taskId":"t-1","status":"working"}],"nextCursor":"c-2"}""")
                "c-2" -> jsonObj("""{"tasks":[{"taskId":"t-2","status":"completed"}],"nextCursor":"c-3"}""")
                "c-3" -> jsonObj("""{"tasks":[{"taskId":"t-3","status":"failed"}]}""")
                else -> error("unexpected cursor $cursor")
            }
        }
        val client = McpTaskClient("srv", rpc, nowMillis = { 1_000L })
        val all = client.listAllTasks()
        assertEquals(listOf("t-1", "t-2", "t-3"), all.map(McpTaskDescriptor::taskId))
        assertEquals(listOf(null, "c-2", "c-3"), pages)

        val cyclicRpc = McpTaskRpcTransport { _, _ ->
            jsonObj("""{"tasks":[{"taskId":"t-1","status":"working"}],"nextCursor":"loop"}""")
        }
        assertFailsWith<McpTaskProtocolException> { McpTaskClient("srv", cyclicRpc).listAllTasks() }

        var counter = 0
        val endlessRpc = McpTaskRpcTransport { _, _ ->
            jsonObj("""{"tasks":[],"nextCursor":"c-${++counter}"}""")
        }
        assertFailsWith<McpTaskProtocolException> { McpTaskClient("srv", endlessRpc).listAllTasks(maxPages = 3) }
    }

    @Test
    fun cancelTaskAndParseStatusNotificationFollowStrictRules() = runTest {
        val rpc = McpTaskRpcTransport { method, params ->
            assertEquals(McpTaskExtension.METHOD_TASKS_CANCEL, method)
            assertEquals("t-cancel", params["taskId"]!!.jsonPrimitive.content)
            jsonObj("""{"taskId":"t-cancel","status":"cancelled","statusMessage":"Cancelled by user"}""")
        }
        val client = McpTaskClient("srv", rpc, nowMillis = { 5_000L })
        val cancelled = client.cancelTask("t-cancel")
        assertEquals(McpTaskStatus.CANCELLED, cancelled.status)
        assertEquals("Cancelled by user", cancelled.statusMessage)

        val validPush = McpServerNotification.Custom(
            method = McpTaskExtension.NOTIFICATION_TASKS_STATUS,
            params = jsonObj("""{"taskId":"t-push","status":"input_required","statusMessage":"Need MFA","pollInterval":750}"""),
        )
        val parsed = assertNotNull(client.parseStatusNotification(validPush))
        assertEquals("t-push", parsed.taskId)
        assertEquals(McpTaskStatus.INPUT_REQUIRED, parsed.status)
        assertEquals("Need MFA", parsed.statusMessage)
        assertEquals(750L, parsed.pollIntervalMillis)

        val badPush = McpServerNotification.Custom(
            method = McpTaskExtension.NOTIFICATION_TASKS_STATUS,
            params = jsonObj("""{"taskId":"t-push","status":"unknown_status"}"""),
        )
        assertNull(client.parseStatusNotification(badPush))
        assertNull(client.parseStatusNotification(McpServerNotification.Custom("notifications/other", JsonObject(emptyMap()))))
    }

    @Test
    fun rpcTransportAdaptersWorkWithRealMcpClientAndRawHttpTransport() = runTest {
        var polls = 0
        val mcpHttp = RecordingStreamTransport { req ->
            val id = req.rpcId()
            when (req.rpcMethod()) {
                McpTaskExtension.METHOD_TASKS_GET -> when (++polls) {
                    1 -> jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"taskId":"t-7","status":"working","pollInterval":250}}""")
                    2 -> jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"taskId":"t-7","status":"input_required","statusMessage":"Confirm"}}""")
                    else -> jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"taskId":"t-7","status":"completed"}}""")
                }
                McpTaskExtension.METHOD_TASKS_RESULT -> jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"done"}]}}""")
                else -> jsonEvents("""{"jsonrpc":"2.0","id":$id,"error":{"code":-32601,"message":"not found"}}""")
            }
        }
        val mcpClient = McpClient.http("https://mcp.test/rpc", mcpHttp, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026)
        val taskClient = McpTaskClient("srv-client", mcpClient)

        assertEquals(McpTaskStatus.WORKING, taskClient.getTask("t-7").status)
        assertEquals(McpTaskStatus.INPUT_REQUIRED, taskClient.getTask("t-7").status)
        assertEquals(McpTaskStatus.COMPLETED, taskClient.getTask("t-7").status)
        assertEquals("done", taskClient.getTaskResult("t-7")["content"]!!.toString().let { if ("done" in it) "done" else it })
    }

    @Test
    fun httpRpcTransportSupportsJsonSseRpcErrorsAndHttpFailures() = runTest {
        var callIndex = 0
        val http = RecordingStreamTransport { req ->
            val id = req.rpcId()
            assertEquals("Bearer tok", req.headers["Authorization"])
            assertEquals(req.rpcMethod(), req.headers["Mcp-Method"])
            when (++callIndex) {
                1 -> sseChunkEvents(
                    listOf(
                        "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}\n\n".encodeToByteArray(),
                        "data: {\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":{\"taskId\":\"t-sse\",\"status\":\"working\"}}\n\n".encodeToByteArray(),
                    ),
                )
                2 -> jsonEvents("""{"jsonrpc":"2.0","id":$id,"error":{"code":-32002,"message":"Task not found"}}""")
                else -> statusEvents(503, "Service Unavailable")
            }
        }
        val rpc = McpTaskRpcTransport.fromHttp(
            url = "https://tasks.test/rpc",
            http = http,
            headers = { mapOf("Authorization" to "Bearer tok") },
        )
        val client = McpTaskClient("srv-http", rpc)

        assertEquals(McpTaskStatus.WORKING, client.getTask("t-sse").status)
        val rpcErr = assertFailsWith<McpTaskRpcException> { client.getTask("t-missing") }
        assertEquals(-32002, rpcErr.code)
        assertTrue(rpcErr.isTaskNotFound)

        val httpErr = assertFailsWith<McpTaskTransportException> { client.getTask("t-503") }
        assertEquals(503, httpErr.statusCode)
        assertTrue(httpErr.retryable)
    }

    private fun discoveryWith(capabilitiesJson: String): McpServerDiscovery =
        McpServerDiscovery(
            protocolVersion = "2026-07-28",
            capabilities = jsonObj(capabilitiesJson),
        )

    private fun jsonObj(raw: String): JsonObject =
        Json.parseToJsonElement(raw).jsonObject
}
