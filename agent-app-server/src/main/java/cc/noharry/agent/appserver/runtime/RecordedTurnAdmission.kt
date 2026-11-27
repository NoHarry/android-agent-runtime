package cc.noharry.agent.appserver.runtime

/** Invalidates queued outside exchanges before clearing or replacing their storage root. */
internal class RecordedTurnAdmission {
    private var epoch = 0L
    private var clearing = 0

    @Synchronized fun ticket(): Long? = epoch.takeIf { clearing == 0 }
    @Synchronized fun accepts(ticket: Long): Boolean = clearing == 0 && ticket == epoch
    @Synchronized fun invalidate() { epoch++ }

    @Synchronized fun beginClear() {
        epoch++
        clearing++
    }

    @Synchronized fun endClear() {
        check(clearing > 0)
        epoch++
        clearing--
    }
}
