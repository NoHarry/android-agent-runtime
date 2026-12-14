package cc.noharry.agent.kernel.core.context
/** Reattach the same request instructions when the paused loop resumes. */
internal fun BootstrapPromptResolver.withContextSuffix(suffix: String): BootstrapPromptResolver =
    if (suffix.isBlank()) this else BootstrapPromptResolver { scene, session ->
        val base = resolve(scene, session)
        base.copy(text = base.text + "\n\n" + suffix)
    }
