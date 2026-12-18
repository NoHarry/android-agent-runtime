@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.rpc

import cc.noharry.agent.appserver.core.AppServer
import cc.noharry.agent.appserver.core.ServerConnectionSession
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.SwarmBoardParams
import cc.noharry.agent.appserver.protocol.SwarmBoardResult
import cc.noharry.agent.appserver.protocol.SwarmCloseParams
import cc.noharry.agent.appserver.protocol.SwarmCloseResult
import cc.noharry.agent.appserver.protocol.SwarmPostParams
import cc.noharry.agent.appserver.protocol.SwarmPostResult
import cc.noharry.agent.appserver.protocol.SwarmStatusParams
import cc.noharry.agent.appserver.protocol.SwarmStatusResult
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.kit.board.BoardMemberState
import cc.noharry.agent.kit.board.BoardMutationResult
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.TreeId
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement

/** Handles canonical `swarm/{status,board,post,close}` JSON-RPC methods on behalf of [SessionRpcRouter]. */
internal class SwarmRpcHandler(private val server: AppServer) {
    suspend fun tryHandle(conn: ServerConnectionSession, req: JsonRpcRequest): Pair<Boolean, JsonElement?> =
        when (req.method) {
            ClientRequests.SWARM_STATUS.name -> true to encode(SwarmStatusResult.serializer(), handleStatus(req.params))
            ClientRequests.SWARM_BOARD.name -> true to encode(SwarmBoardResult.serializer(), handleBoard(req.params))
            ClientRequests.SWARM_POST.name -> true to encode(SwarmPostResult.serializer(), handlePost(conn, req.params))
            ClientRequests.SWARM_CLOSE.name -> true to encode(SwarmCloseResult.serializer(), handleClose(req.params))
            else -> false to null
        }

    private suspend fun handleStatus(raw: JsonElement?): SwarmStatusResult {
        val p = decode(SwarmStatusParams.serializer(), raw)
        val treeId = resolveTreeOrReject(p.sessionId)
        server.swarmHost.ensureTreeAttached(treeId)
        val st = server.swarmHost.coordinator.status(treeId)
        val snap = server.swarmHost.board.snapshot(treeId)
        return SwarmStatusResult(
            sessionId = p.sessionId,
            treeId = treeId.value,
            boardHeadSeq = st.headSeq,
            members = st.members.map { server.swarmHost.toMemberDto(treeId, it) },
            tasks = snap.tasks.values.map { server.swarmHost.toTaskDto(it) },
            stalled = st.stalled,
        )
    }

    private suspend fun handleBoard(raw: JsonElement?): SwarmBoardResult {
        val p = decode(SwarmBoardParams.serializer(), raw)
        val treeId = resolveTreeOrReject(p.sessionId)
        server.swarmHost.ensureTreeAttached(treeId)
        val snap = server.swarmHost.board.snapshot(treeId)
        val viewerId = snap.memberBySessionId(p.sessionId)?.memberId
            ?: if (p.sessionId == treeId.value) "coordinator" else p.sessionId
        val after = p.afterSeq ?: 0L
        val visible = snap.messages.filter { it.seq > after && it.isVisibleTo(viewerId) }
        val page = if (p.afterSeq != null) visible.take(p.limit) else visible.takeLast(p.limit)
        return SwarmBoardResult(
            sessionId = p.sessionId,
            treeId = treeId.value,
            headSeq = snap.headSeq,
            messages = page.map { server.swarmHost.toMessageDto(it) },
            tasks = snap.tasks.values.map { server.swarmHost.toTaskDto(it) },
            hasMore = visible.size > page.size,
        )
    }

    private suspend fun handlePost(conn: ServerConnectionSession, raw: JsonElement?): SwarmPostResult {
        val p = decode(SwarmPostParams.serializer(), raw)
        conn.requireEndpointUnchanged(server.currentConfig().canonicalEndpoint, ClientRequests.SWARM_POST.name)
        val treeId = resolveTreeOrReject(p.sessionId)
        server.swarmHost.ensureTreeAttached(treeId)
        return when (val res = server.swarmHost.coordinator.postMessage(treeId, SessionId(p.sessionId), p.body, p.directedTo)) {
            is BoardMutationResult.Applied -> {
                val seq = res.assignedSeq
                val msg = res.snapshot.messages.firstOrNull { it.seq == seq }
                SwarmPostResult(
                    sessionId = p.sessionId,
                    treeId = treeId.value,
                    seq = seq,
                    mentions = msg?.mentions.orEmpty(),
                    broadcastAll = msg?.broadcastAll ?: false,
                )
            }
            is BoardMutationResult.Rejected -> throw RpcErrorMapper.rejected(res.code, res.reason)
        }
    }

    private suspend fun handleClose(raw: JsonElement?): SwarmCloseResult {
        val p = decode(SwarmCloseParams.serializer(), raw)
        val treeId = resolveTreeOrReject(p.sessionId)
        server.swarmHost.ensureTreeAttached(treeId)
        val reason = p.reason ?: "closed"
        val target = p.memberId
        if (target != null) {
            val resolved = server.swarmHost.board.snapshot(treeId).memberByName(target)
            val closed = server.swarmHost.coordinator.closeMember(treeId, target, reason)
            return SwarmCloseResult(p.sessionId, if (closed && resolved != null) listOf(resolved.memberId) else emptyList())
        }
        val activeIds = server.swarmHost.board.snapshot(treeId).members.values
            .filter { it.state != BoardMemberState.CLOSED }
            .map { it.memberId }
        val closedIds = buildList {
            for (id in activeIds) {
                if (server.swarmHost.coordinator.closeMember(treeId, id, reason)) add(id)
            }
        }
        return SwarmCloseResult(p.sessionId, closedIds)
    }

    private suspend fun resolveTreeOrReject(sessionId: String): TreeId =
        server.config.store.getSummary(SessionId(sessionId), includeDeleted = false)?.treeId
            ?: throw RpcErrorMapper.rejected(RpcErrorMapper.CODE_SESSION_NOT_FOUND, "Session '$sessionId' not found.")

    private fun <T> decode(serializer: KSerializer<T>, raw: JsonElement?): T =
        ProtocolJson.decodeFromJsonElement(serializer, raw ?: throw RpcErrorMapper.invalidParams("Missing JSON-RPC params."))

    private fun <T> encode(serializer: KSerializer<T>, value: T): JsonElement =
        ProtocolJson.encodeToJsonElement(serializer, value)
}
