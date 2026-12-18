package cc.noharry.agent.appserver.protocol

import kotlinx.serialization.Serializable

/** Projected lifecycle state of one persistent Swarm member on a tree board. */
@ExperimentalAppServerApi
@Serializable
enum class SwarmMemberStateDto {
    REGISTERED,
    READY,
    RUNNING,
    PARKING,
    PARKED,
    FAILED,
    BLOCKED,
    CLOSING,
    CLOSED,
}

/** Public roster entry for one Swarm member. */
@ExperimentalAppServerApi
@Serializable
data class SwarmMemberDto(
    val memberId: String,
    val name: String,
    val preset: String,
    val sessionId: String,
    val workspaceId: String? = null,
    val state: SwarmMemberStateDto = SwarmMemberStateDto.REGISTERED,
    val parkedSinceSeq: Long? = null,
    val mentionsOnly: Boolean = true,
    val generation: Long = 0L,
    val lastError: String? = null,
) {
    init {
        require(memberId.isNotBlank()) { "memberId must not be blank." }
        require(name.isNotBlank()) { "name must not be blank." }
        require(preset.isNotBlank()) { "preset must not be blank." }
        require(sessionId.isNotBlank()) { "sessionId must not be blank." }
    }
}

/** One durable message posted to a tree's shared Swarm board stream. */
@ExperimentalAppServerApi
@Serializable
data class BoardMessageDto(
    val seq: Long,
    val fromMemberId: String,
    val fromName: String = "",
    val mentions: List<String> = emptyList(),
    val broadcastAll: Boolean = false,
    val directedTo: String? = null,
    val body: String,
    val createdAtEpochMillis: Long = 0L,
) {
    init {
        require(seq >= 0L) { "seq must not be negative." }
        require(fromMemberId.isNotBlank()) { "fromMemberId must not be blank." }
    }
}

/** One durable task tracked on a tree's shared Swarm board stream. */
@ExperimentalAppServerApi
@Serializable
data class BoardTaskDto(
    val taskId: String,
    val title: String,
    val status: String,
    val ownerMemberId: String? = null,
    val summary: String? = null,
    val updatedAtEpochMillis: Long = 0L,
) {
    init {
        require(taskId.isNotBlank()) { "taskId must not be blank." }
        require(title.isNotBlank()) { "title must not be blank." }
        require(status.isNotBlank()) { "status must not be blank." }
    }
}

@ExperimentalAppServerApi
@Serializable
data class SwarmStatusParams(val sessionId: String) {
    init { require(sessionId.isNotBlank()) { "sessionId must not be blank." } }
}

@ExperimentalAppServerApi
@Serializable
data class SwarmStatusResult(
    val sessionId: String,
    val treeId: String,
    val boardHeadSeq: Long = 0L,
    val members: List<SwarmMemberDto> = emptyList(),
    val tasks: List<BoardTaskDto> = emptyList(),
    val stalled: Boolean = false,
)

@ExperimentalAppServerApi
@Serializable
data class SwarmBoardParams(
    val sessionId: String,
    val afterSeq: Long? = null,
    val limit: Int = 100,
) {
    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank." }
        require(afterSeq == null || afterSeq >= 0L) { "afterSeq must not be negative." }
        require(limit > 0) { "limit must be positive." }
    }
}

@ExperimentalAppServerApi
@Serializable
data class SwarmBoardResult(
    val sessionId: String,
    val treeId: String = "",
    val headSeq: Long = 0L,
    val messages: List<BoardMessageDto> = emptyList(),
    val tasks: List<BoardTaskDto> = emptyList(),
    val hasMore: Boolean = false,
)

@ExperimentalAppServerApi
@Serializable
data class SwarmPostParams(
    val sessionId: String,
    val body: String,
    val directedTo: String? = null,
) {
    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank." }
        require(body.isNotBlank()) { "body must not be blank." }
        require(directedTo == null || directedTo.isNotBlank()) { "directedTo must not be blank." }
    }
}

@ExperimentalAppServerApi
@Serializable
data class SwarmPostResult(
    val sessionId: String,
    val treeId: String = "",
    val seq: Long,
    val mentions: List<String> = emptyList(),
    val broadcastAll: Boolean = false,
)

@ExperimentalAppServerApi
@Serializable
data class SwarmCloseParams(
    val sessionId: String,
    val memberId: String? = null,
    val reason: String? = null,
) {
    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank." }
        require(memberId == null || memberId.isNotBlank()) { "memberId must not be blank." }
    }
}

@ExperimentalAppServerApi
@Serializable
data class SwarmCloseResult(
    val sessionId: String,
    val closedMemberIds: List<String> = emptyList(),
)

/** Lossless Channel A notification pushed whenever a durable message or task commits on the Swarm board. */
@ExperimentalAppServerApi
@Serializable
data class BoardUpdatedNotification(
    val sessionId: String,
    val treeId: String,
    val headSeq: Long,
    val message: BoardMessageDto? = null,
    val task: BoardTaskDto? = null,
)

/** Lossless Channel A notification pushed whenever a Swarm member registers, parks, wakes, fails, or closes. */
@ExperimentalAppServerApi
@Serializable
data class SwarmRosterChangedNotification(
    val sessionId: String,
    val treeId: String,
    val headSeq: Long,
    val member: SwarmMemberDto,
    val reason: String = "updated",
)
