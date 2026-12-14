import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CentralReleaseCompletenessVerifierTest {
    private val group = "cc.noharry"
    private val version = "1.0.0"
    private val kmpModules = setOf(
        "agent-api", "agent-app-protocol", "agent-acp",
        "agent-runtime", "agent-app-server", "agent-app-models",
    )
    private val nonKmpModules = setOf("agent-a2a", "agent-android-use", "agent-exec-js", "agent-bom")
    private val kmpSuffixes = listOf("", "-jvm", "-android", "-iosarm64", "-iossimulatorarm64")

    private val rootGateTasks = setOf(
        ":verifyCentralPublishCompleteness",
        ":verifyKmpReleaseGates",
        ":verifyKmpMetadataAndKlibs",
        ":verifyCentralReleaseReady",
    )

    private fun expectedFullRelease(): Map<String, Set<String>> {
        val kmp = kmpModules.associateWith { mod -> kmpSuffixes.map { "$group:$mod$it:$version" }.toSet() }
        val nonKmp = nonKmpModules.associateWith { mod -> setOf("$group:$mod:$version") }
        return kmp + nonKmp
    }

    private fun requiredCentralTasks(): Set<String> =
        rootGateTasks + CentralReleaseCompletenessVerifier.expectedPrepareTaskPaths(kmpModules + nonKmpModules)

    @Test
    fun fullRootPublishToMavenCentralOnMacOsPasses() {
        val expected = expectedFullRelease()
        val triggers = expected.keys.map { ":$it:publishToMavenCentral" }.toSet()
        val required = requiredCentralTasks()
        val problems = CentralReleaseCompletenessVerifier.verify(
            scheduledTriggerTasks = triggers,
            scheduledPublishGavsByModule = expected,
            expectedModuleGavs = expected,
            enabledScheduledTaskPaths = required,
            requiredTaskPaths = required,
            macOsHost = true,
            hostOsName = "Mac OS X",
        )
        assertEquals("Full 10-module / 34-coordinate Central release must pass: $problems", emptyList<String>(), problems)
    }

    @Test
    fun nonCentralInvocationSuchAsMavenLocalPassesUnrestricted() {
        val expected = expectedFullRelease()
        val problems = CentralReleaseCompletenessVerifier.verify(
            scheduledTriggerTasks = emptySet(),
            scheduledPublishGavsByModule = emptyMap(),
            expectedModuleGavs = expected,
            enabledScheduledTaskPaths = emptySet(),
            requiredTaskPaths = requiredCentralTasks(),
            macOsHost = false,
            hostOsName = "Linux",
        )
        assertEquals(emptyList<String>(), problems)
    }

    @Test
    fun singleModuleCentralPublishIsRejectedOnSimulatedMacOs() {
        val expected = expectedFullRelease()
        val partialScheduled = mapOf("agent-api" to expected.getValue("agent-api"))
        val problems = CentralReleaseCompletenessVerifier.verify(
            scheduledTriggerTasks = setOf(":agent-api:publishToMavenCentral"),
            scheduledPublishGavsByModule = partialScheduled,
            expectedModuleGavs = expected,
            enabledScheduledTaskPaths = rootGateTasks + ":agent-api:prepareMavenCentralPublishing",
            requiredTaskPaths = requiredCentralTasks(),
            macOsHost = true,
            hostOsName = "Mac OS X",
        )
        assertTrue("Expected partial Central rejection: $problems", problems.any { "Partial Maven Central publication is forbidden" in it })
        assertTrue("Expected 1/10 modules and 5/34 coordinates count: $problems", problems.any { "1/10 modules (5/34 coordinates)" in it })
        assertTrue("Expected 9 missing modules: $problems", problems.any { "Missing Maven Central publish tasks for 9 module(s)" in it })
        assertTrue("Expected 29 missing coordinates: $problems", problems.any { "Missing 29 of 34 expected Maven Central coordinates" in it })
        assertTrue("Expected 9 missing preparation tasks: $problems", problems.any { "preparation task(s) (9/10)" in it })
    }

    @Test
    fun singlePublicationCentralPublishIsRejectedOnSimulatedMacOs() {
        val expected = expectedFullRelease()
        val singleCoord = mapOf("agent-runtime" to setOf("$group:agent-runtime:$version"))
        val problems = CentralReleaseCompletenessVerifier.verify(
            scheduledTriggerTasks = setOf(":agent-runtime:publishKotlinMultiplatformPublicationToMavenCentralRepository"),
            scheduledPublishGavsByModule = singleCoord,
            expectedModuleGavs = expected,
            enabledScheduledTaskPaths = rootGateTasks + ":agent-runtime:prepareMavenCentralPublishing",
            requiredTaskPaths = requiredCentralTasks(),
            macOsHost = true,
            hostOsName = "Mac OS X",
        )
        assertTrue("Expected 1/10 modules (1/34 coordinates): $problems", problems.any { "1/10 modules (1/34 coordinates)" in it })
        assertTrue("Expected incomplete module agent-runtime: $problems", problems.any { "Incomplete Maven Central publication set for module(s): [agent-runtime]" in it })
        assertTrue("Expected 33 missing coordinates: $problems", problems.any { "Missing 33 of 34 expected Maven Central coordinates" in it })
    }

    @Test
    fun singleExcludedCoordinateIsRejectedOnSimulatedMacOs() {
        val expected = expectedFullRelease()
        val missingBom = expected.filterKeys { it != "agent-bom" }
        val problems = CentralReleaseCompletenessVerifier.verify(
            scheduledTriggerTasks = expected.keys.map { ":$it:publishToMavenCentral" }.toSet(),
            scheduledPublishGavsByModule = missingBom,
            expectedModuleGavs = expected,
            enabledScheduledTaskPaths = requiredCentralTasks(),
            requiredTaskPaths = requiredCentralTasks(),
            macOsHost = true,
            hostOsName = "Mac OS X",
        )
        assertTrue("Expected 9/10 modules (33/34 coordinates): $problems", problems.any { "9/10 modules (33/34 coordinates)" in it })
        assertTrue("Expected agent-bom listed as missing: $problems", problems.any { "agent-bom" in it })
    }

    @Test
    fun prepareOnlyCentralTriggerWithoutUploadsIsRejected() {
        val expected = expectedFullRelease()
        val problems = CentralReleaseCompletenessVerifier.verify(
            scheduledTriggerTasks = setOf(":agent-api:prepareMavenCentralPublishing"),
            scheduledPublishGavsByModule = emptyMap(),
            expectedModuleGavs = expected,
            enabledScheduledTaskPaths = rootGateTasks + ":agent-api:prepareMavenCentralPublishing",
            requiredTaskPaths = requiredCentralTasks(),
            macOsHost = true,
            hostOsName = "Mac OS X",
        )
        assertTrue("Expected 0/10 modules (0/34 coordinates): $problems", problems.any { "0/10 modules (0/34 coordinates)" in it })
        assertTrue("Expected 34 missing coordinates: $problems", problems.any { "Missing 34 of 34 expected Maven Central coordinates" in it })
    }

    @Test
    fun missingSingleProjectPrepareTaskFailsEvenWhenAllThirtyFourGavsAndRootGatesPresent() {
        val expected = expectedFullRelease()
        val required = requiredCentralTasks()
        val missingBomPrepare = ":agent-bom:prepareMavenCentralPublishing"
        val enabledWithoutBomPrepare = required - missingBomPrepare
        val triggers = expected.keys.map { ":$it:publishToMavenCentral" }.toSet()

        val verifyProblems = CentralReleaseCompletenessVerifier.verify(
            scheduledTriggerTasks = triggers,
            scheduledPublishGavsByModule = expected,
            expectedModuleGavs = expected,
            enabledScheduledTaskPaths = enabledWithoutBomPrepare,
            requiredTaskPaths = required,
            macOsHost = true,
            hostOsName = "Mac OS X",
        )
        assertTrue("Expected missing prepare task diagnostic: $verifyProblems", verifyProblems.any { missingBomPrepare in it })
        assertTrue("Expected 1/10 missing preparation tasks: $verifyProblems", verifyProblems.any { "preparation task(s) (1/10)" in it })

        val graphProblems = CentralReleaseCompletenessVerifier.verifyRequiredGatesNotExcluded(
            scheduledTriggerTasks = triggers,
            enabledScheduledTaskPaths = enabledWithoutBomPrepare,
            requiredTaskPaths = required,
        )
        assertEquals(1, graphProblems.size)
        assertTrue("Expected task-graph guard to reject excluded/disabled prepare task: $graphProblems", missingBomPrepare in graphProblems.single())
    }

    @Test
    fun excludedOrDisabledRequiredTasksAreRejectedDuringCentralPublish() {
        val required = requiredCentralTasks()
        val enabledMissingGatesAndPrepare = required - setOf(
            ":verifyCentralReleaseReady",
            ":verifyKmpMetadataAndKlibs",
            ":verifyKmpReleaseGates",
            ":agent-runtime:prepareMavenCentralPublishing",
        )
        val problems = CentralReleaseCompletenessVerifier.verifyRequiredGatesNotExcluded(
            scheduledTriggerTasks = setOf(":agent-api:publishToMavenCentral"),
            enabledScheduledTaskPaths = enabledMissingGatesAndPrepare,
            requiredTaskPaths = required,
        )
        assertEquals(1, problems.size)
        assertTrue(problems.single().contains(":verifyCentralReleaseReady"))
        assertTrue(problems.single().contains(":verifyKmpMetadataAndKlibs"))
        assertTrue(problems.single().contains(":verifyKmpReleaseGates"))
        assertTrue(problems.single().contains(":agent-runtime:prepareMavenCentralPublishing"))

        val nonCentralProblems = CentralReleaseCompletenessVerifier.verifyRequiredGatesNotExcluded(
            scheduledTriggerTasks = emptySet(),
            enabledScheduledTaskPaths = setOf(":agent-api:publishToMavenLocal"),
            requiredTaskPaths = required,
        )
        assertEquals(emptyList<String>(), nonCentralProblems)
    }
}
