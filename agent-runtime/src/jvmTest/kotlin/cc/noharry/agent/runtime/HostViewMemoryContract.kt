package cc.noharry.agent.runtime

/**
 * Section 9's approved rootless policy evicts entire idle logs, where 0.5 evicted only its model-history cache.
 * Keep the independent fixtures untouched and apply these exact view changes only to the expected side. All events
 * and turn results remain compared, including those of conversations that were subsequently evicted.
 */
internal object HostViewMemoryContract {
    fun expected(name: String, source: String): String {
        if (name == "h08b") {
            // 1.0.0 EffectiveToolExecutionPolicy + P0-2: post-dispatch mutating backend failures preserve commitStatus=UNKNOWN and retryable=false.
            return source.replace(
                """{"ok":false,"code":"BACKEND_CALL_FAILED","message":"tool open_window broke","retryable":true}""",
                """{"ok":false,"code":"BACKEND_CALL_FAILED","message":"tool open_window broke","commitStatus":"UNKNOWN","retryable":false}""",
            )
        }
        if (name != "h23" && name != "h29") return source
        var resumedFirst = false
        return source.lineSequence().mapNotNull { line ->
            if (line == "== turn n0t2") resumedFirst = true
            when {
                name == "h29" && line.startsWith("    o0 ") -> null
                name == "h23" && line.startsWith("  -- item ") && "turn=n0t1 " in line -> null
                name == "h23" && !resumedFirst && (line.startsWith("    n0 ") || line.startsWith("    n1 ")) -> null
                name == "h23" && resumedFirst && (line.startsWith("    n1 ") || line.startsWith("    n2 ")) -> null
                name == "h23" && resumedFirst && line.startsWith("    n0 ") -> line.replace("upd=later", "upd=new")
                else -> line
            }
        }.joinToString("\n")
    }
}
