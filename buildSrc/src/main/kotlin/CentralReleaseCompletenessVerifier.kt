/**
 * Pure verifier enforcing that any Maven Central publication invocation schedules the complete multi-module
 * release (all 10 published modules / all 34 Maven coordinates) rather than a partial subset.
 */
object CentralReleaseCompletenessVerifier {
    fun verify(
        scheduledTriggerTasks: Set<String>,
        scheduledPublishGavsByModule: Map<String, Set<String>>,
        expectedModuleGavs: Map<String, Set<String>>,
        macOsHost: Boolean,
        hostOsName: String,
    ): List<String> {
        if (scheduledTriggerTasks.isEmpty()) return emptyList()
        val expectedModules = expectedModuleGavs.keys.sorted()
        val expectedAllGavs = expectedModuleGavs.values.flatten().toSet()
        val scheduledAllGavs = scheduledPublishGavsByModule.values.flatten().toSet()
        val scheduledModules = scheduledPublishGavsByModule.filterValues { it.isNotEmpty() }.keys
        val missingModules = expectedModules.filter { it !in scheduledModules }
        val partialModules = expectedModules.filter { mod ->
            val scheduled = scheduledPublishGavsByModule[mod].orEmpty()
            scheduled.isNotEmpty() && (expectedModuleGavs.getValue(mod) - scheduled).isNotEmpty()
        }
        val missingGavs = (expectedAllGavs - scheduledAllGavs).sorted()
        val unexpectedGavs = (scheduledAllGavs - expectedAllGavs).sorted()
        if (missingModules.isEmpty() && partialModules.isEmpty() && missingGavs.isEmpty() && unexpectedGavs.isEmpty()) {
            return emptyList()
        }
        val triggerPreview = scheduledTriggerTasks.sorted().let { list ->
            if (list.size <= 5) list.toString() else "${list.take(5)} (+${list.size - 5} more)"
        }
        val problems = mutableListOf(
            "Partial Maven Central publication is forbidden: scheduled ${scheduledModules.size}/${expectedModules.size} " +
                "modules (${scheduledAllGavs.size}/${expectedAllGavs.size} coordinates) via $triggerPreview.",
        )
        if (missingModules.isNotEmpty()) {
            problems += "Missing Maven Central publish tasks for ${missingModules.size} module(s): $missingModules."
        }
        if (partialModules.isNotEmpty()) {
            problems += "Incomplete Maven Central publication set for module(s): $partialModules."
        }
        if (missingGavs.isNotEmpty()) {
            problems += "Missing ${missingGavs.size} of ${expectedAllGavs.size} expected Maven Central coordinates: $missingGavs."
        }
        if (unexpectedGavs.isNotEmpty()) {
            problems += "Unexpected Maven Central coordinates outside release manifest: $unexpectedGavs."
        }
        if (!macOsHost) {
            problems += "Current host is '$hostOsName'; Maven Central releases must run on macOS so all 6 iOS publications exist."
        }
        problems += "Invoke `./gradlew publishToMavenCentral` or `./gradlew publishAndReleaseToMavenCentral` from the " +
            "root project on macOS so all ${expectedModules.size} published modules (${expectedAllGavs.size} coordinates) deploy together."
        return problems
    }

    fun verifyRequiredGatesNotExcluded(
        scheduledTriggerTasks: Set<String>,
        scheduledTaskPaths: Set<String>,
        requiredGateTaskPaths: Set<String>,
    ): List<String> {
        if (scheduledTriggerTasks.isEmpty()) return emptyList()
        val excluded = (requiredGateTaskPaths - scheduledTaskPaths).sorted()
        if (excluded.isEmpty()) return emptyList()
        return listOf(
            "Cannot exclude required Maven Central release gate task(s) $excluded when publishing to Maven Central.",
        )
    }
}
