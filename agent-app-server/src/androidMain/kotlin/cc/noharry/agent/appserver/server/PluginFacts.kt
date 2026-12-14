@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.AppServerPluginApi
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.LogProjection
import kotlinx.serialization.json.JsonObject

/** A plugin's log records: a conversation when named, otherwise the storage root's host stream. */
@AppServerPluginApi
interface PluginFacts {
    /** The plugin id when it fits a fact namespace; a stable derived namespace otherwise. */
    val namespace: String

    /** Durable before it returns. Repeating a kind and key in one log returns the original record's seq. */
    suspend fun append(threadId: String?, kind: String, body: JsonObject, key: String? = null): Long

    /** Queues a frequent fact without waiting for storage; limited to a burst of 30, replenishing one a second. */
    fun post(threadId: String?, kind: String, body: JsonObject)

    suspend fun putBlob(threadId: String?, bytes: ByteArray, mediaType: String): String
    suspend fun readBlob(threadId: String?, sha256: String): ByteArray?

    /** One record by seq, with blob-backed values expanded, and the same visibility as this plugin's projection. */
    suspend fun event(threadId: String?, seq: Long): SessionEvent? = null

    /** The reducer reads this plugin's facts and runtime records, independently for each log. */
    fun <S : Any> projection(projection: LogProjection<S>): FactView<S>

    /** Pure rendering for this plugin's fact kind; null keeps a fact out of the transcript. */
    fun renders(kind: String, row: (Fact) -> TranscriptRow?)
}

@AppServerPluginApi
interface FactView<S : Any> {
    suspend fun thread(threadId: String): S
    suspend fun host(): S

    /**
     * Follows the host stream (`threadId` null) immediately. Stored conversations, including the one open at startup,
     * are read after the list fills or a 30-second wait elapses, with live changes passed on as they come.
     * A follower can receive the same state more than once. Stops with the plugin or when closed. The callback may
     * run on a background thread.
     */
    fun follow(listener: (threadId: String?, state: S) -> Unit): AutoCloseable

    /**
     * The host stream's state alone, at once and after each change of it, for a follower that needs no conversation's:
     * no conversation is read for it, at a start or at a turn. Stops with the plugin or when closed. The callback may
     * run on a background thread.
     */
    fun followHost(listener: (state: S) -> Unit): AutoCloseable = follow { threadId, state -> if (threadId == null) listener(state) }
}

@AppServerPluginApi
data class Fact(
    val threadId: String?,
    val seq: Long,
    val at: Long,
    val kind: String,
    val key: String?,
    val body: JsonObject,
    val callId: String?,
    val turnId: String?,
)

@AppServerPluginApi
data class TranscriptRow(val role: TranscriptRole, val text: String, val title: String? = null)
