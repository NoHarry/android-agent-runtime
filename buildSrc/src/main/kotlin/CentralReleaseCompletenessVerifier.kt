/**
 * Pure verifier enforcing that any Maven Central publication invocation schedules the complete multi-module
 * release (all 10 published modules / all 34 Maven coordinates and all enabled root gate + project preparation tasks)
 * rather than a partial subset.
 */
object CentralReleaseCompletenessVerifier {
    fun expectedPrepareTaskPaths(expectedModules: Collection<String>): Set<String> =
        expectedModules.sorted().mapTo(linkedSetOf()) { ":$it:prepareMavenCentralPublishing" }

    fun verify(
        scheduledTriggerTasks: Set<String>,
        scheduledPublishGavsByModule: Map<String, Set<String>>,
        expectedModuleGavs: Map<String, Set<String>>,
        enabledScheduledTaskPaths: Set<String>,
        requiredTaskPaths: Set<String>,
        macOsHost: Boolean,
        hostOsName: String,
    ): List<String> {
        if (scheduledTriggerTasks.isEmpty()) return emptyList()
        val report = inspect(scheduledPublishGavsByModule, expectedModuleGavs, enabledScheduledTaskPaths, requiredTaskPaths)
        if (report.isComplete) return emptyList()
        return formatProblems(scheduledTriggerTasks, report, macOsHost, hostOsName)
    }

    fun verifyRequiredGatesNotExcluded(
        scheduledTriggerTasks: Set<String>,
        enabledScheduledTaskPaths: Set<String>,
        requiredTaskPaths: Set<String>,
    ): List<String> {
        if (scheduledTriggerTasks.isEmpty()) return emptyList()
        val missing = (requiredTaskPaths - enabledScheduledTaskPaths).sorted()
        if (missing.isEmpty()) return emptyList()
        return listOf(
            "Cannot exclude or disable required Maven Central release task(s) $missing when publishing to Maven Central.",
        )
    }

    private data class CompletenessReport(
        val expectedModuleCount: Int,
        val scheduledModuleCount: Int,
        val expectedGavCount: Int,
        val scheduledGavCount: Int,
        val expectedPrepareTaskCount: Int,
        val missingModules: List<String>,
        val partialModules: List<String>,
        val missingGavs: List<String>,
        val unexpectedGavs: List<String>,
        val missingPrepareTasks: List<String>,
        val missingGateTasks: List<String>,
    ) {
        val isComplete: Boolean
            get() = missingModules.isEmpty() && partialModules.isEmpty() && missingGavs.isEmpty() &&
                unexpectedGavs.isEmpty() && missingPrepareTasks.isEmpty() && missingGateTasks.isEmpty()
    }

    private fun inspect(
        scheduledPublishGavsByModule: Map<String, Set<String>>,
        expectedModuleGavs: Map<String, Set<String>>,
        enabledScheduledTaskPaths: Set<String>,
        requiredTaskPaths: Set<String>,
    ): CompletenessReport {
        val expectedModules = expectedModuleGavs.keys.sorted()
        val expectedAllGavs = expectedModuleGavs.values.flatten().toSet()
        val scheduledAllGavs = scheduledPublishGavsByModule.values.flatten().toSet()
        val scheduledModules = scheduledPublishGavsByModule.filterValues { it.isNotEmpty() }.keys
        val expectedPrepareTasks = expectedPrepareTaskPaths(expectedModules)
        return CompletenessReport(
            expectedModuleCount = expectedModules.size,
            scheduledModuleCount = scheduledModules.size,
            expectedGavCount = expectedAllGavs.size,
            scheduledGavCount = scheduledAllGavs.size,
            expectedPrepareTaskCount = expectedPrepareTasks.size,
            missingModules = expectedModules.filter { it !in scheduledModules },
            partialModules = expectedModules.filter { mod ->
                val scheduled = scheduledPublishGavsByModule[mod].orEmpty()
                scheduled.isNotEmpty() && (expectedModuleGavs.getValue(mod) - scheduled).isNotEmpty()
            },
            missingGavs = (expectedAllGavs - scheduledAllGavs).sorted(),
            unexpectedGavs = (scheduledAllGavs - expectedAllGavs).sorted(),
            missingPrepareTasks = (expectedPrepareTasks - enabledScheduledTaskPaths).sorted(),
            missingGateTasks = ((requiredTaskPaths - expectedPrepareTasks) - enabledScheduledTaskPaths).sorted(),
        )
    }

    private fun formatProblems(
        scheduledTriggerTasks: Set<String>,
        report: CompletenessReport,
        macOsHost: Boolean,
        hostOsName: String,
    ): List<String> {
        val triggerPreview = scheduledTriggerTasks.sorted().let { list ->
            if (list.size <= 5) list.toString() else "${list.take(5)} (+${list.size - 5} more)"
        }
        val problems = mutableListOf(
            "Partial Maven Central publication is forbidden: scheduled ${report.scheduledModuleCount}/${report.expectedModuleCount} " +
                "modules (${report.scheduledGavCount}/${report.expectedGavCount} coordinates) via $triggerPreview.",
        )
        if (report.missingModules.isNotEmpty()) {
            problems += "Missing Maven Central publish tasks for ${report.missingModules.size} module(s): ${report.missingModules}."
        }
        if (report.partialModules.isNotEmpty()) {
            problems += "Incomplete Maven Central publication set for module(s): ${report.partialModules}."
        }
        if (report.missingGavs.isNotEmpty()) {
            problems += "Missing ${report.missingGavs.size} of ${report.expectedGavCount} expected Maven Central coordinates: ${report.missingGavs}."
        }
        if (report.unexpectedGavs.isNotEmpty()) {
            problems += "Unexpected Maven Central coordinates outside release manifest: ${report.unexpectedGavs}."
        }
        if (report.missingPrepareTasks.isNotEmpty()) {
            problems += "Missing or disabled Maven Central preparation task(s) " +
                "(${report.missingPrepareTasks.size}/${report.expectedPrepareTaskCount}): ${report.missingPrepareTasks}."
        }
        if (report.missingGateTasks.isNotEmpty()) {
            problems += "Missing or disabled required Maven Central gate task(s): ${report.missingGateTasks}."
        }
        if (!macOsHost) {
            problems += "Current host is '$hostOsName'; Maven Central releases must run on macOS so all 6 iOS publications exist."
        }
        problems += "Invoke `./gradlew publishToMavenCentral` or `./gradlew publishAndReleaseToMavenCentral` from the " +
            "root project on macOS so all ${report.expectedModuleCount} published modules (${report.expectedGavCount} coordinates) deploy together."
        return problems
    }
}
