package cc.noharry.agent.runtime.log

import cc.noharry.agent.ThreadStatus
import cc.noharry.agent.runtime.log.projections.ThreadProjection
import cc.noharry.agent.runtime.log.store.MemoryLogStorage
import cc.noharry.agent.runtime.log.store.MemoryLogUsage

/**
 * Shared by every facade of an explicit [inMemory] store. Admission pins and eviction use the same short-lived lock.
 *
 * Active/writing threads and their parent/child families are hard-protected. Idle threads are grouped into atomic
 * parent+children families:
 * 1. Undelivered finished child families have soft priority up to half the budget (`maxThreads / 2`, `maxBytes / 2`)
 *    so recent idle conversations are never starved and abandoned families cannot break the thread cap (S5).
 * 2. Plain idle families evict oldest-first.
 * 3. Remaining soft-protected families (`WAITING_FOR_ANSWER` and remaining undelivered families) evict oldest-first
 *    when the hard limit (`maxThreads`, `maxBytes`) is still exceeded.
 */
internal class MemoryRetention(
    private val logs: ThreadLogs,
) {
    private val lock = Any()
    private val writers = HashMap<String, Int>()

    fun pin(thread: String?) {
        if (logs.root == null && thread != null) synchronized(lock) { writers[thread] = writers.getOrDefault(thread, 0) + 1 }
    }

    fun unpin(thread: String?) {
        if (logs.root == null && thread != null) synchronized(lock) {
            val left = checkNotNull(writers[thread]) - 1
            if (left == 0) writers.remove(thread) else writers[thread] = left
        }
    }

    fun retain(active: Set<String>, maxThreads: Int, maxBytes: Long) {
        if (logs.root != null || logs.closed) return
        synchronized(lock) {
            if (logs.closed) return
            val storage = logs.openedStorage() as? MemoryLogStorage ?: return
            val held = storage.usage()
            var count = held.size
            var bytes = held.sumOf { it.bytes }
            if (count <= maxThreads && bytes <= maxBytes) return
            val hardProtected = (active + writers.keys).toMutableSet()
            val families = idleFamilies(held, hardProtected)
            val ordered = orderForEviction(families, maxThreads / 2, maxBytes / 2)
            for (family in ordered) {
                if (count <= maxThreads && bytes <= maxBytes) break
                for (member in family.members) {
                    if (logs.closed) return
                    if (logs.delete(member.thread)) { count--; bytes -= member.bytes }
                }
            }
        }
    }

    private fun idleFamilies(held: List<MemoryLogUsage>, hardProtected: MutableSet<String>): List<IdleFamily> {
        val parents = HashMap<String, String>()
        val waiting = HashSet<String>()
        val pendingReports = HashSet<String>()
        // A pinned writer may be inside a reducer. Do not wait for its log while holding the pin lock.
        for (usage in held) {
            if (usage.thread in hardProtected) continue
            logs.open(usage.thread)?.read(ThreadProjection) { state ->
                state.parent?.thread?.let { parents[usage.thread] = it }
                if (state.status == ThreadStatus.WAITING_FOR_ANSWER) waiting += usage.thread
                if (state.pendingChildReports > 0) pendingReports += usage.thread
            }
        }
        expandFamilies(parents, hardProtected)
        val idle = held.filterNot { it.thread in hardProtected }
        val grouped = LinkedHashMap<String, MutableList<MemoryLogUsage>>()
        for (usage in idle) {
            val root = rootAncestor(usage.thread, parents)
            grouped.getOrPut(root) { ArrayList() } += usage
        }
        return grouped.values.map { members ->
            IdleFamily(
                members = members,
                waiting = members.any { it.thread in waiting },
                pendingChild = members.any { it.thread in pendingReports },
                lastAt = members.maxOf { it.lastAt },
                bytes = members.sumOf { it.bytes },
            )
        }
    }

    private fun orderForEviction(families: List<IdleFamily>, pendingCap: Int, pendingByteCap: Long): List<IdleFamily> {
        val pendingOnly = families.filter { it.pendingChild && !it.waiting }.sortedBy { it.lastAt }
        var pCount = pendingOnly.sumOf { it.members.size }
        var pBytes = pendingOnly.sumOf { it.bytes }
        val excessPending = ArrayList<IdleFamily>()
        val keptPending = ArrayList<IdleFamily>()
        for (family in pendingOnly) {
            if (pCount > pendingCap || pBytes > pendingByteCap) {
                excessPending += family
                pCount -= family.members.size
                pBytes -= family.bytes
            } else keptPending += family
        }
        val plain = families.filter { !it.waiting && !it.pendingChild }.sortedBy { it.lastAt }
        val waiting = families.filter { it.waiting }.sortedBy { it.lastAt }
        return excessPending + plain + keptPending + waiting
    }

    private fun expandFamilies(parents: Map<String, String>, protected: MutableSet<String>) {
        do {
            val before = protected.size
            for ((child, parent) in parents) {
                if (child in protected || parent in protected) { protected += child; protected += parent }
            }
        } while (before != protected.size)
    }

    private fun rootAncestor(thread: String, parents: Map<String, String>): String {
        var current = thread
        val seen = HashSet<String>()
        while (seen.add(current)) {
            current = parents[current] ?: break
        }
        return current
    }

    private class IdleFamily(
        val members: List<MemoryLogUsage>,
        val waiting: Boolean,
        val pendingChild: Boolean,
        val lastAt: Long,
        val bytes: Long,
    )
}
