package cc.noharry.agent.runtime.thread

import cc.noharry.agent.Question
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.ThreadStatus

/**
 * A thread as its turns start from it: its options, its times and status, and the blocking question it waits on, read
 * from its log's state (P3); [generation] is the handle's, so a handle of a deleted thread is told apart from one of a
 * thread made again with its id.
 */
internal data class ThreadRecord(
    val id: String,
    val options: ThreadOptions,
    val createdAt: Long,
    val updatedAt: Long,
    val status: ThreadStatus = ThreadStatus.IDLE,
    val pendingQuestion: Question? = null,
    val generation: Long = 0L,
)
