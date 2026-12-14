package cc.noharry.agent.appserver.protocol.transport

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcCodec
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcMessage
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow

/** Default bounded buffer capacity for in-process and Flutter/iOS/Android bridge message channels. */
const val DEFAULT_CHANNEL_CAPACITY: Int = 256

/** Point-in-time delivery and backpressure counters observed on a [BoundedMessageChannel]. */
data class MessageChannelMetrics(
    val sentCount: Long = 0L,
    val receivedCount: Long = 0L,
    val droppedCount: Long = 0L,
    val capacity: Int = DEFAULT_CHANNEL_CAPACITY,
    val isClosed: Boolean = false,
)

/**
 * A two-way pipe of [JsonRpcMessage]s; [incoming] closes when the other end goes away.
 *
 * String-frame overloads ([send] taking `String`, [receive], [incomingFrames]) and [close] with an optional cause
 * provide a ready-to-use JSON frame bridge for Flutter, iOS, and Android hosts while keeping structured [JsonRpcMessage]
 * callers compatible.
 */
interface MessageChannel {
    val incoming: ReceiveChannel<JsonRpcMessage>

    suspend fun send(message: JsonRpcMessage)

    /** Decodes a raw JSON-RPC frame and sends it over this channel. */
    suspend fun send(message: String) = send(JsonRpcCodec.decode(message))

    /** Receives the next structured message, returning null after a clean close or rethrowing any close cause. */
    suspend fun receiveMessage(): JsonRpcMessage? {
        val result = incoming.receiveCatching()
        if (result.isSuccess) return result.getOrThrow()
        result.exceptionOrNull()?.let { throw it }
        return null
    }

    /** Receives the next JSON-RPC message encoded as a JSON string, or null once closed cleanly. */
    suspend fun receive(): String? = receiveMessage()?.let(JsonRpcCodec::encode)

    /** Stream of encoded JSON-RPC frames from [incoming] until the channel closes. */
    fun incomingFrames(): Flow<String> = incoming.receiveAsFlow().map(JsonRpcCodec::encode)

    fun close()

    /** Closes this channel, optionally propagating [cause] to peer readers and subsequent sends. */
    fun close(cause: Throwable?) {
        close()
    }
}

/**
 * A [MessageChannel] backed by explicit bounded Kotlin coroutine channels with configurable [capacity],
 * [onBufferOverflow] (defaulting to [BufferOverflow.SUSPEND] for real backpressure), non-blocking [trySend],
 * drop callbacks, and clean/error [close] propagation.
 */
@OptIn(ExperimentalAtomicApi::class)
class BoundedMessageChannel private constructor(
    private val incomingChannel: Channel<JsonRpcMessage>,
    private val outgoingChannel: Channel<JsonRpcMessage>,
    val capacity: Int,
    val onBufferOverflow: BufferOverflow,
    private val onDropped: (JsonRpcMessage) -> Unit,
    private val sentCounter: AtomicLong,
    private val receivedCounter: AtomicLong,
    private val droppedCounter: AtomicLong,
    private val closedFlag: AtomicBoolean,
    private val closeCauseRef: AtomicReference<Throwable?>,
) : MessageChannel {
    override val incoming: ReceiveChannel<JsonRpcMessage> = incomingChannel

    /** The error passed to [close], or null if still open or closed cleanly. */
    val closeCause: Throwable? get() = closeCauseRef.load()

    /** True once [close] has been invoked on this end or both underlying pipes are closed. */
    @OptIn(DelicateCoroutinesApi::class)
    val isClosed: Boolean
        get() = closedFlag.load() || (outgoingChannel.isClosedForSend && incomingChannel.isClosedForReceive)

    override suspend fun send(message: JsonRpcMessage) {
        outgoingChannel.send(message)
        sentCounter.fetchAndAdd(1L)
    }

    override suspend fun send(message: String) {
        send(JsonRpcCodec.decode(message))
    }

    /**
     * Non-blocking send for platform bridge callbacks. Returns true if accepted by the buffer; returns false when the
     * buffer is full or closed, invoking [onDropped] and incrementing [MessageChannelMetrics.droppedCount] on overflow.
     */
    fun trySend(message: JsonRpcMessage): Boolean {
        val result = outgoingChannel.trySend(message)
        if (result.isSuccess) {
            sentCounter.fetchAndAdd(1L)
            return true
        }
        if (!result.isClosed) {
            droppedCounter.fetchAndAdd(1L)
            onDropped(message)
        }
        return false
    }

    /** Non-blocking JSON-RPC frame send for platform bridge callbacks. */
    fun trySend(message: String): Boolean = trySend(JsonRpcCodec.decode(message))

    override suspend fun receiveMessage(): JsonRpcMessage? {
        val result = incomingChannel.receiveCatching()
        if (result.isSuccess) {
            receivedCounter.fetchAndAdd(1L)
            return result.getOrThrow()
        }
        result.exceptionOrNull()?.let { throw it }
        return null
    }

    override suspend fun receive(): String? = receiveMessage()?.let(JsonRpcCodec::encode)

    override fun incomingFrames(): Flow<String> = incomingChannel.receiveAsFlow().map { message ->
        receivedCounter.fetchAndAdd(1L)
        JsonRpcCodec.encode(message)
    }

    /** Current delivery, receive, and drop counters for observability and bridge diagnostics. */
    fun metrics(): MessageChannelMetrics = MessageChannelMetrics(
        sentCount = sentCounter.load(),
        receivedCount = receivedCounter.load(),
        droppedCount = droppedCounter.load(),
        capacity = capacity,
        isClosed = isClosed,
    )

    override fun close() = close(null)

    override fun close(cause: Throwable?) {
        if (closedFlag.compareAndSet(expectedValue = false, newValue = true) && cause != null) {
            closeCauseRef.compareAndSet(expectedValue = null, newValue = cause)
        }
        outgoingChannel.close(cause)
        incomingChannel.close(cause)
    }

    companion object {
        /**
         * Creates a connected bidirectional pair of bounded channels: what one end sends, the other receives,
         * with explicit backpressure controlled by [capacity] and [onBufferOverflow].
         */
        fun pair(
            capacity: Int = DEFAULT_CHANNEL_CAPACITY,
            onBufferOverflow: BufferOverflow = BufferOverflow.SUSPEND,
            onDropped: (JsonRpcMessage) -> Unit = {},
        ): Pair<BoundedMessageChannel, BoundedMessageChannel> {
            validateCapacity(capacity)
            val firstDropped = AtomicLong(0L)
            val secondDropped = AtomicLong(0L)
            val toSecond = Channel<JsonRpcMessage>(capacity, onBufferOverflow) { dropped ->
                firstDropped.fetchAndAdd(1L)
                onDropped(dropped)
            }
            val toFirst = Channel<JsonRpcMessage>(capacity, onBufferOverflow) { dropped ->
                secondDropped.fetchAndAdd(1L)
                onDropped(dropped)
            }
            val first = createEnd(toFirst, toSecond, capacity, onBufferOverflow, onDropped, firstDropped)
            val second = createEnd(toSecond, toFirst, capacity, onBufferOverflow, onDropped, secondDropped)
            return first to second
        }

        /** Creates a single self-connected bounded channel (sends feed its own [incoming] buffer). */
        fun loopback(
            capacity: Int = DEFAULT_CHANNEL_CAPACITY,
            onBufferOverflow: BufferOverflow = BufferOverflow.SUSPEND,
            onDropped: (JsonRpcMessage) -> Unit = {},
        ): BoundedMessageChannel {
            validateCapacity(capacity)
            val dropped = AtomicLong(0L)
            val pipe = Channel<JsonRpcMessage>(capacity, onBufferOverflow) { evict ->
                dropped.fetchAndAdd(1L)
                onDropped(evict)
            }
            return createEnd(pipe, pipe, capacity, onBufferOverflow, onDropped, dropped)
        }

        private fun createEnd(
            incoming: Channel<JsonRpcMessage>,
            outgoing: Channel<JsonRpcMessage>,
            capacity: Int,
            onBufferOverflow: BufferOverflow,
            onDropped: (JsonRpcMessage) -> Unit,
            droppedCounter: AtomicLong,
        ): BoundedMessageChannel = BoundedMessageChannel(
            incomingChannel = incoming,
            outgoingChannel = outgoing,
            capacity = capacity,
            onBufferOverflow = onBufferOverflow,
            onDropped = onDropped,
            sentCounter = AtomicLong(0L),
            receivedCounter = AtomicLong(0L),
            droppedCounter = droppedCounter,
            closedFlag = AtomicBoolean(false),
            closeCauseRef = AtomicReference(null),
        )

        private fun validateCapacity(capacity: Int) {
            val validSpecial = capacity == Channel.RENDEZVOUS || capacity == Channel.BUFFERED || capacity == Channel.UNLIMITED
            require(capacity > 0 || validSpecial) {
                "Channel capacity must be positive or a standard Channel capacity constant, got $capacity"
            }
        }
    }
}

/**
 * Two ends of one connection inside the process: what one sends the other receives, as is, with no encoding. The
 * messages already hold their params as JSON trees, so the two sides share nothing they could change under each other.
 */
object InProcessChannels {
    fun pair(
        capacity: Int = DEFAULT_CHANNEL_CAPACITY,
        onBufferOverflow: BufferOverflow = BufferOverflow.SUSPEND,
        onDropped: (JsonRpcMessage) -> Unit = {},
    ): Pair<BoundedMessageChannel, BoundedMessageChannel> =
        BoundedMessageChannel.pair(capacity = capacity, onBufferOverflow = onBufferOverflow, onDropped = onDropped)
}
