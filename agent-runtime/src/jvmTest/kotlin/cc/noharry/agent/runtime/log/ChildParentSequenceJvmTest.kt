package cc.noharry.agent.runtime.log

internal class ChildParentSequenceTestOnMemory : ChildParentSequenceTest() {
    override val driver: StoreDriver = MemoryDriver
}

internal class ChildParentSequenceTestOnJdbc : ChildParentSequenceTest() {
    override val driver: StoreDriver = JdbcDriver
}
