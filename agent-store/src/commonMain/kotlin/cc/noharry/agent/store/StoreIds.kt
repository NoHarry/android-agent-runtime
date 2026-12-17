package cc.noharry.agent.store

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import kotlin.jvm.JvmInline
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** Stable identifier for a single-owner session tree (root session plus its subagent streams). */
@ExperimentalAgentRuntimeApi @Serializable @JvmInline
value class TreeId(val value: String) {
    init { require(value.isNotBlank()) { "TreeId must not be blank." } }
    override fun toString(): String = value
    companion object { val HOST: TreeId = TreeId("__host__") }
}

/** Stable identifier for an ordered event stream within a tree (session stream or host stream). */
@ExperimentalAgentRuntimeApi @Serializable @JvmInline
value class StreamId(val value: String) {
    init { require(value.isNotBlank()) { "StreamId must not be blank." } }
    override fun toString(): String = value
    companion object {
        val HOST: StreamId = StreamId("host")
        fun forSession(sessionId: SessionId): StreamId = StreamId(sessionId.value)
    }
}

/** Client-chosen idempotency key uniquely identifying one logical storage mutation. */
@ExperimentalAgentRuntimeApi @Serializable @JvmInline
value class OperationId(val value: String) {
    init { require(value.isNotBlank()) { "OperationId must not be blank." } }
    override fun toString(): String = value
}

/** Stable identifier for a stream-scoped binary object attached to a commit. */
@ExperimentalAgentRuntimeApi @Serializable @JvmInline
value class ObjectId(val value: String) {
    init { require(value.isNotBlank()) { "ObjectId must not be blank." } }
    override fun toString(): String = value
}

/** Stable identifier for a durable work or cross-tree delivery item. */
@ExperimentalAgentRuntimeApi @Serializable @JvmInline
value class DeliveryId(val value: String) {
    init { require(value.isNotBlank()) { "DeliveryId must not be blank." } }
    override fun toString(): String = value
}

/** Tiered durability policy for storage commits. */
@ExperimentalAgentRuntimeApi @Serializable
enum class DurabilityMode { NO_SYNC, BARRIER_SYNC, STRICT_SYNC }

/** Write authorization token presented on commits and object chunk staging. */
@ExperimentalAgentRuntimeApi
sealed interface WriteAuthority {
    @ExperimentalAgentRuntimeApi
    data class TreeOwner(val treeId: TreeId, val epoch: Long) : WriteAuthority {
        init { require(epoch > 0L) { "TreeOwner epoch must be positive." } }
    }
    @ExperimentalAgentRuntimeApi
    data class HostOwner(val epoch: Long) : WriteAuthority {
        init { require(epoch > 0L) { "HostOwner epoch must be positive." } }
    }
    @ExperimentalAgentRuntimeApi
    data object Ingress : WriteAuthority
}

/** Storage limits shared across backends. */
@ExperimentalAgentRuntimeApi
object StoreLimits {
    const val MAX_OBJECT_BYTES: Long = 16L * 1024L * 1024L
    const val DEFAULT_CHUNK_BYTES: Int = 256 * 1024
}

@InternalAgentRuntimeApi
object SessionIdSerializer : KSerializer<SessionId> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("cc.noharry.agent.session.SessionId", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: SessionId) = encoder.encodeString(value.value)
    override fun deserialize(decoder: Decoder): SessionId = SessionId(decoder.decodeString())
}

@InternalAgentRuntimeApi
object TurnIdSerializer : KSerializer<TurnId> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("cc.noharry.agent.session.TurnId", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: TurnId) = encoder.encodeString(value.value)
    override fun deserialize(decoder: Decoder): TurnId = TurnId(decoder.decodeString())
}
