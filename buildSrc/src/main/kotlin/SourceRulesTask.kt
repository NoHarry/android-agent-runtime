import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * The repository's source rules: file/function length limits, conversation-log boundaries, stdout prohibition,
 * Android ICU regex bare-brace checks, explicit first-party `providerConcurrency`, global package prefix, and
 * `@InternalAppServerApi` / test-level declaration boundaries.
 */
abstract class SourceRulesTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val appServerApiLevelsFile: RegularFileProperty

    @get:Internal
    abstract val rootDirectory: DirectoryProperty

    init {
        group = "verification"
        description = "Checks file/function sizes, conversation-log boundaries, stdout, ICU regex braces, " +
            "providerConcurrency, package prefix, and @InternalAppServerApi boundaries."
    }

    @TaskAction
    fun check() {
        val root = rootDirectory.get().asFile
        val testSymbols = appServerApiLevelsFile.orNull?.asFile?.takeIf { it.isFile }
            ?.let { parseTestLevelApiSymbols(it.readText()) }
            ?: TestLevelApiSymbols.EMPTY
        val problems = sources.files.sortedBy { it.path }.flatMap { file ->
            checkSource(file.relativeTo(root).path, file.readText(), testSymbols)
        }
        if (problems.isNotEmpty()) {
            throw GradleException("Source rules failed:\n" + problems.joinToString("\n"))
        }
    }

    internal data class TestLevelApiSymbols(
        val topLevelSimpleNames: Set<String>,
        val memberRefs: List<Pair<String, String>>,
    ) {
        companion object {
            val EMPTY = TestLevelApiSymbols(emptySet(), emptyList())
        }
    }

    companion object {
        const val MAX_FILE_LINES = 1000
        const val MAX_FUNCTION_LINES = 50

        private val MAIN_SOURCE_SET = Regex("""(?:^|/)src/(?:main|[a-z][A-Za-z0-9]*Main)/""")
        private val PACKAGE_SCOPE = Regex("""^(?:agent-[^/]+|samples/[^/]+)/src/.+\.(?:kt|java)$""")
        private val PACKAGE_LINE = Regex("""^\s*package\s+(.+?)\s*;?\s*$""")
        private val IDENT_SEGMENT = Regex("""^[A-Za-z_][A-Za-z0-9_]*$""")
        private val A2A_VENDORED_PREFIXES = listOf(
            "agent-a2a/src/main/java/org/a2aproject/sdk/",
            "agent-a2a/src/test/java/org/a2aproject/sdk/",
        )
        private val SYSTEM_OUT_PRINTLN = Regex("""\bSystem\s*\.\s*out\s*\.\s*println\b""")
        private val STRICT_SYSTEM_OUT = Regex("""\bSystem\s*\.\s*out\s*\.\s*print(?:ln|f)?\s*\(""")
        private val STRICT_KOTLIN_PRINT = Regex("""(?<![.\w:])(?:kotlin\s*\.\s*io\s*\.\s*)?print(?:ln)?\s*\(""")
        private val FUN_PRINT_PREFIX = Regex("""\bfun\s+$""")
        private val INTERNAL_APP_SERVER_API = Regex("""\bInternalAppServerApi\b""")
        private val PROVIDER_TYPES = setOf("ToolProvider", "McpClientProvider", "ModelClient", "ExecEngine")
        private val OVERRIDE_CONCURRENCY = Regex("""\boverride\s+val\s+providerConcurrency\b""")
        private val INLINE_ANNOTS = """(?:@[A-Za-z_][A-Za-z0-9_.:]*(?:\([^)]*\))?\s+)*"""
        private val NAMED_TYPE_DECL = Regex(
            """(?m)^[ \t]*${INLINE_ANNOTS}((?:(?:public|private|protected|internal|open|abstract|final|sealed|data|value|inner|companion|expect|actual|enum|annotation)\s+)*)(class|object)\s+([A-Za-z_][A-Za-z0-9_]*)""",
        )
        private val ANON_OBJECT_DECL = Regex("""\bobject\s*:""")
        private val TYPE_DECL_LINE = Regex(
            """^\s*${INLINE_ANNOTS}(?:(?:public|private|protected|internal|open|abstract|final|sealed|data|value|inner|companion|expect|actual|enum|annotation)\s+)*(?:class|interface|object)\b""",
        )
        private val KOTLIN_MODIFIERS =
            """(?:public|private|protected|internal|open|abstract|final|sealed|companion|expect|actual|suspend|inline|noinline|crossinline|operator|infix|tailrec|override|external|\s)*"""
        private val KOTLIN_FUN_DECL = Regex(
            """^\s*${INLINE_ANNOTS}${KOTLIN_MODIFIERS}fun\s+(?:<[^>{]+>\s+)?(?:[A-Za-z_][A-Za-z0-9_<>,?.\s]*\.)?([A-Za-z_][A-Za-z0-9_]*)\s*\(""",
        )
        private val JAVA_METHOD_DECL = Regex(
            """^\s*${INLINE_ANNOTS}(?:public|private|protected|static|final|abstract|synchronized|native|\s)+""" +
                """[A-Za-z0-9_<>\[\],\s?]+\s+([A-Za-z_][A-Za-z0-9_]*)\s*\(""",
        )

        /**
         * Pre-existing untouched annotated/multiline functions exceeding 50 lines before the stricter parser was
         * enabled. Any growth above these exact spans — or any new function above 50 lines — fails the check.
         */
        private val LEGACY_LONG_FUNCTIONS = mapOf(
            "agent-app-models/src/androidHostTest/kotlin/cc/noharry/agent/appserver/models/AppRequestRebuildScenariosTest.kt::runScenario" to 61,
            "agent-app-server/src/androidHostTest/kotlin/cc/noharry/agent/appserver/runtime/ClearRuntimeDataPreservesPlansTest.kt::clearRuntimeDataPreservesPlansHistoryBlobsAndKeepsPluginFollowerAlive" to 98,
            "agent-app-server/src/androidHostTest/kotlin/cc/noharry/agent/appserver/runtime/ClearRuntimeDataPreservesPlansTest.kt::clearRuntimeDataSucceedsAndPreservesValidPlansWhenHostStreamHasCorruptAndRetiredRows" to 56,
            "agent-app-server/src/androidHostTest/kotlin/cc/noharry/agent/appserver/runtime/PromptPrefixTest.kt::comparesImageContentByDigestWithoutRetainingRawImageBytes" to 67,
            "agent-app-server/src/androidHostTest/kotlin/cc/noharry/agent/appserver/runtime/SubagentReportProcessKillTest.kt::recoverReportThroughRealAppServer" to 51,
            "agent-app-server/src/androidHostTest/kotlin/cc/noharry/agent/appserver/server/TranscriptLiveRestoreTest.kt::liveDurableRowsEqualReloadAndStoreRestart" to 52,
            "agent-app-server/src/androidHostTest/kotlin/cc/noharry/agent/appserver/session/DraftProtectionAndPruneTest.kt::pruneSessionsProtectsOpenAcpThreadsAndInboundSubmissionsWhilePruningAbandonedThreadsAndKeepingHiddenOnes" to 64,
            "agent-app-server/src/androidMain/kotlin/cc/noharry/agent/appserver/model/HostedSearchValidation.kt::runHostedSearchValidation" to 59,
            "agent-app-server/src/androidMain/kotlin/cc/noharry/agent/appserver/runtime/RuntimeBuilder.kt::buildRuntime" to 183,
            "agent-app-server/src/androidMain/kotlin/cc/noharry/agent/appserver/runtime/RuntimeRunScope.kt::buildScopedRuntime" to 64,
            "agent-app-server/src/androidMain/kotlin/cc/noharry/agent/appserver/runtime/RuntimeSessionMaintenance.kt::launchHostedSearchValidation" to 53,
            "agent-app-server/src/androidMain/kotlin/cc/noharry/agent/appserver/runtime/RuntimeSessionRunner.kt::launchObservedRuntime" to 66,
            "agent-app-server/src/androidMain/kotlin/cc/noharry/agent/appserver/runtime/RuntimeSessionRunner.kt::finalizeRun" to 110,
            "agent-runtime/src/androidMain/kotlin/cc/noharry/agent/vfs/saf/SafStreamSupport.kt::scanSafTextStream" to 57,
            "agent-runtime/src/commonMain/kotlin/cc/noharry/agent/mcp/McpDialects.kt::handleHttp400" to 56,
            "agent-runtime/src/commonMain/kotlin/cc/noharry/agent/mcp/auth/McpOAuth2Provider.kt::performInteractiveOrRequireAuth" to 54,
            "agent-runtime/src/commonMain/kotlin/cc/noharry/agent/mcp/auth/OAuthTokenClient.kt::parseTokenResponse" to 51,
            "agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/kernel/core/context/RuntimeContextHooks.kt::collectHostContext" to 60,
            "agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/kernel/core/loop/NativeRoundRunner.kt::collect" to 202,
            "agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/kernel/core/loop/NativeRoundRunner.kt::finishToolCall" to 63,
            "agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/kernel/core/loop/NativeToolLoop.kt::continueLoop" to 192,
            "agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/kernel/core/loop/NativeToolLoop.kt::collectRoundWithRetry" to 77,
            "agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/kernel/core/loop/NativeToolLoop.kt::resumeAfterApproval" to 71,
            "agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/AgentRuntimeConstruction.kt::createRuntime" to 72,
            "agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/probe/RunMeta.kt::buildRunMeta" to 113,
            "agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/run/NativeLoopFactory.kt::loop" to 69,
            "agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/thread/DefaultAgentThread.kt::execute" to 51,
            "agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/thread/DefaultThreadRuntime.kt::deleteThreadIfIdleEmpty" to 82,
            "agent-runtime/src/jvmAndAndroidMain/kotlin/cc/noharry/agent/runtime/thread/ThreadLogRecords.kt::start" to 64,
            "agent-runtime/src/jvmTest/kotlin/cc/noharry/agent/migrator/Format4MigratorTest.kt::insertV1AlphaThread" to 75,
            "agent-runtime/src/jvmTest/kotlin/cc/noharry/agent/runtime/HostViewGoldenTurnsTest.kt::h14_cancel" to 56,
            "agent-runtime/src/jvmTest/kotlin/cc/noharry/agent/runtime/HostViewGoldenTurnsTest.kt::h16_failures" to 62,
            "agent-runtime/src/jvmTest/kotlin/cc/noharry/agent/runtime/log/CoreIsolationTest.kt::c4FirstEntryGroupRefusalCorruptsFoldAndDoesNotLeakIntoSnapshots" to 56,
            "agent-runtime/src/jvmTest/kotlin/cc/noharry/agent/runtime/log/DiagnosticRecordIndependenceTest.kt::inspectMutatedCopy" to 76,
            "agent-runtime/src/jvmTest/kotlin/cc/noharry/agent/runtime/log/LogPerformanceRecoveryTest.kt::c6_incrementalSnapshotRecoversCleanlyWhenChunkPartIsMissingOrCorruptAndAfterHistoryEdit" to 51,
            "agent-runtime/src/jvmTest/kotlin/cc/noharry/agent/runtime/probe/ProbeResumeLifecycleTest.kt::baseFactory" to 51,
        )

        internal fun checkSource(
            rawPath: String,
            text: String,
            testSymbols: TestLevelApiSymbols = TestLevelApiSymbols.EMPTY,
        ): List<String> {
            val path = rawPath.replace(File.separatorChar, '/')
            val extension = path.substringAfterLast('.', "")
            val isKotlin = extension != "java"
            val lines = text.reader().readLines()
            val cleanText = SourceSanitizer.sanitize(text, isKotlin)
            val cleanLines = cleanText.reader().readLines()
            val problems = mutableListOf<String>()
            problems += ConversationFileRules.problems(path, text)
            if (lines.size > MAX_FILE_LINES) problems += "$path: ${lines.size} lines, above $MAX_FILE_LINES"
            problems += stdoutProblems(path, cleanText)
            problems += functionLengthProblems(path, cleanLines, extension)
            problems += packagePrefixProblems(path, cleanLines, isKotlin)
            problems += internalAppServerApiProblems(path, cleanText, testSymbols)
            problems += regexBraceProblems(path, text)
            problems += providerConcurrencyProblems(path, cleanText)
            return problems
        }

        internal fun parseTestLevelApiSymbols(levelsText: String): TestLevelApiSymbols {
            val testFqns = levelsText.reader().readLines()
                .mapNotNull { line ->
                    val parts = line.split(" | ")
                    parts[0].trim().takeIf { parts.size >= 2 && parts[1].trim() == "test" }
                }
                .toSet()
            val topLevel = linkedSetOf<String>()
            val memberRefs = mutableListOf<Pair<String, String>>()
            testFqns.forEach { fqn ->
                val segs = fqn.split('.')
                val capIdx = segs.indexOfFirst { it.firstOrNull()?.isUpperCase() == true }
                if (capIdx < 0) return@forEach
                val topFqn = segs.take(capIdx + 1).joinToString(".")
                if (topFqn == fqn) {
                    topLevel += segs[capIdx]
                } else if (topFqn !in testFqns && capIdx + 1 < segs.size) {
                    memberRefs += segs[capIdx] to segs[capIdx + 1]
                }
            }
            return TestLevelApiSymbols(topLevel, memberRefs.distinct())
        }

        internal fun isMainSource(path: String): Boolean =
            (path.endsWith(".kt") || path.endsWith(".java")) &&
                !path.startsWith("buildSrc/") &&
                MAIN_SOURCE_SET.containsMatchIn(path)

        internal fun stdoutProblems(path: String, cleanText: String): List<String> {
            val strict = isMainSource(path) && !path.startsWith("samples/")
            val hitLines = linkedSetOf<Int>()
            val sysPattern = if (strict) STRICT_SYSTEM_OUT else SYSTEM_OUT_PRINTLN
            sysPattern.findAll(cleanText).forEach { match ->
                hitLines += lineNumberAt(cleanText, match.range.first)
            }
            if (strict) {
                STRICT_KOTLIN_PRINT.findAll(cleanText).forEach { match ->
                    val prefix = cleanText.substring(0, match.range.first)
                    if (!FUN_PRINT_PREFIX.containsMatchIn(prefix)) {
                        hitLines += lineNumberAt(cleanText, match.range.first)
                    }
                }
            }
            return hitLines.sorted().map { "$path:$it: use a logger or trace event, not stdout" }
        }

        internal fun packagePrefixProblems(path: String, cleanLines: List<String>, isKotlin: Boolean = true): List<String> {
            if (!PACKAGE_SCOPE.matches(path)) return emptyList()
            val rawDeclared = cleanLines.firstNotNullOfOrNull { PACKAGE_LINE.matchEntire(it)?.groupValues?.get(1) }
            val segments = rawDeclared?.let { parsePackageSegments(it, isKotlin) }
            val allowedVendored = A2A_VENDORED_PREFIXES.any(path::startsWith)
            val expectedPrefix = if (allowedVendored) listOf("org", "a2aproject", "sdk") else listOf("cc", "noharry", "agent")
            val ok = segments != null && segments.size >= expectedPrefix.size &&
                segments.take(expectedPrefix.size) == expectedPrefix
            if (ok) return emptyList()
            return listOf("$path:1: package '${rawDeclared ?: "<missing>"}' must be under ${expectedPrefix.joinToString(".")}.*")
        }

        private fun parsePackageSegments(raw: String, isKotlin: Boolean): List<String>? {
            val parts = mutableListOf<String>()
            var i = 0
            while (i < raw.length) {
                if (raw[i] == '`') {
                    if (!isKotlin) return null
                    val close = raw.indexOf('`', i + 1)
                    if (close <= i + 1) return null
                    parts += raw.substring(i + 1, close)
                    i = close + 1
                } else {
                    val start = i
                    while (i < raw.length && raw[i] != '.') i++
                    val seg = raw.substring(start, i)
                    if (!IDENT_SEGMENT.matches(seg)) return null
                    parts += seg
                }
                if (i < raw.length) {
                    if (raw[i] != '.' || i == raw.lastIndex) return null
                    i++
                }
            }
            return parts.takeIf { it.isNotEmpty() }
        }

        internal fun internalAppServerApiProblems(
            path: String,
            cleanText: String,
            testSymbols: TestLevelApiSymbols = TestLevelApiSymbols.EMPTY,
        ): List<String> {
            if (!isMainSource(path) || path.startsWith("agent-app-server/")) return emptyList()
            val problems = mutableListOf<Pair<Int, String>>()
            INTERNAL_APP_SERVER_API.findAll(cleanText).forEach { match ->
                problems += lineNumberAt(cleanText, match.range.first) to
                    "@InternalAppServerApi is for other modules' tests only, not main sources outside agent-app-server"
            }
            testSymbols.topLevelSimpleNames.forEach { symbol ->
                Regex("""\b${Regex.escape(symbol)}\b""").findAll(cleanText).forEach { match ->
                    problems += lineNumberAt(cleanText, match.range.first) to
                        "test-only app-server API '$symbol' (@InternalAppServerApi) must not be referenced in main sources"
                }
            }
            testSymbols.memberRefs.forEach { (owner, member) ->
                val refRegex = Regex("""\b${Regex.escape(owner)}\s*(?:\.\s*INSTANCE\s*)?\.\s*${Regex.escape(member)}\b""")
                refRegex.findAll(cleanText).forEach { match ->
                    problems += lineNumberAt(cleanText, match.range.first) to
                        "test-only app-server API '$owner.$member' (@InternalAppServerApi) must not be referenced in main sources"
                }
            }
            return problems.distinct().sortedBy { it.first }.map { (line, msg) -> "$path:$line: $msg" }
        }

        internal fun regexBraceProblems(path: String, text: String): List<String> =
            if (isMainSource(path)) RegexBraceChecker.problems(path, text) else emptyList()

        internal fun providerConcurrencyProblems(path: String, cleanText: String): List<String> {
            if (!path.startsWith("agent-") || !isMainSource(path) || !path.endsWith(".kt")) return emptyList()
            if (PROVIDER_TYPES.none { it in cleanText }) return emptyList()
            val problems = mutableListOf<String>()
            NAMED_TYPE_DECL.findAll(cleanText).forEach { match ->
                val modifiers = match.groupValues[1]
                if (Regex("""\b(?:abstract|expect|annotation)\b""").containsMatchIn(modifiers)) return@forEach
                checkProviderDecl(path, cleanText, match.range.first, match.range.last + 1, match.groupValues[2], match.groupValues[3], problems)
            }
            ANON_OBJECT_DECL.findAll(cleanText).forEach { match ->
                checkProviderDecl(path, cleanText, match.range.first, match.range.first + "object".length, "object", "<anonymous>", problems)
            }
            return problems
        }

        private fun checkProviderDecl(
            path: String,
            cleanText: String,
            declStart: Int,
            afterName: Int,
            kind: String,
            name: String,
            problems: MutableList<String>,
        ) {
            val headerEnd = findTypeHeaderEnd(cleanText, afterName)
            val header = cleanText.substring(declStart, headerEnd)
            val colon = findTopLevelColon(header)
            if (colon < 0) return
            val supers = splitTopLevelCommas(header.substring(colon + 1).substringBefore(" where "))
            val implemented = supers.firstNotNullOfOrNull(::unDelegatedProviderType) ?: return
            val ctorPart = header.substring(0, colon)
            val hasInCtor = OVERRIDE_CONCURRENCY.containsMatchIn(ctorPart)
            val hasInBody = headerEnd < cleanText.length && cleanText[headerEnd] == '{' &&
                hasDepthOneOverride(cleanText, headerEnd)
            if (!hasInCtor && !hasInBody) {
                val line = lineNumberAt(cleanText, declStart)
                problems += "$path:$line: first-party $kind $name implementing $implemented must declare " +
                    "'override val providerConcurrency' explicitly"
            }
        }

        private fun findTypeHeaderEnd(text: String, start: Int): Int {
            var i = start
            var paren = 0
            var angle = 0
            while (i < text.length) {
                when (text[i]) {
                    '(' -> paren++
                    ')' -> paren = (paren - 1).coerceAtLeast(0)
                    '<' -> angle++
                    '>' -> if (i == 0 || text[i - 1] != '-') angle = (angle - 1).coerceAtLeast(0)
                    '{' -> if (paren == 0 && angle == 0) return i
                    '\n' -> if (paren == 0 && angle == 0 && !continuesTypeHeader(text, start, i)) return i
                }
                i++
            }
            return i
        }

        private fun continuesTypeHeader(text: String, start: Int, newlineIdx: Int): Boolean {
            val next = text.substring(newlineIdx + 1).trimStart()
            val prev = text.substring(start, newlineIdx).trimEnd()
            return next.startsWith(":") || next.startsWith(",") || next.startsWith("where ") ||
                next.startsWith("{") || next.startsWith("by ") || next == "by" ||
                prev.endsWith(":") || prev.endsWith(",") || Regex("""\bby$""").containsMatchIn(prev)
        }

        private fun findTopLevelColon(header: String): Int {
            var paren = 0
            var angle = 0
            for (i in header.indices) {
                when (header[i]) {
                    '(' -> paren++
                    ')' -> paren = (paren - 1).coerceAtLeast(0)
                    '<' -> angle++
                    '>' -> if (i == 0 || header[i - 1] != '-') angle = (angle - 1).coerceAtLeast(0)
                    ':' -> if (paren == 0 && angle == 0) return i
                }
            }
            return -1
        }

        private fun splitTopLevelCommas(text: String): List<String> {
            val parts = mutableListOf<String>()
            var paren = 0
            var angle = 0
            var start = 0
            for (i in text.indices) {
                when (text[i]) {
                    '(' -> paren++
                    ')' -> paren = (paren - 1).coerceAtLeast(0)
                    '<' -> angle++
                    '>' -> if (i == 0 || text[i - 1] != '-') angle = (angle - 1).coerceAtLeast(0)
                    ',' -> if (paren == 0 && angle == 0) {
                        parts += text.substring(start, i)
                        start = i + 1
                    }
                }
            }
            parts += text.substring(start)
            return parts
        }

        private fun unDelegatedProviderType(superEntry: String): String? {
            val trimmed = superEntry.trim()
            if (trimmed.isEmpty() || Regex("""\bby\b""").containsMatchIn(trimmed)) return null
            val rawType = trimmed.substringBefore('(').substringBefore('<').trim()
            val simpleName = rawType.substringAfterLast('.')
            return simpleName.takeIf { it in PROVIDER_TYPES }
        }

        private fun hasDepthOneOverride(text: String, openBrace: Int): Boolean {
            var depth = 0
            val levelOne = StringBuilder()
            var i = openBrace
            while (i < text.length) {
                val ch = text[i++]
                if (ch == '{') depth++
                else if (ch == '}') { if (--depth == 0) break }
                else if (depth == 1) levelOne.append(ch)
            }
            return OVERRIDE_CONCURRENCY.containsMatchIn(levelOne.toString())
        }

        private fun functionLengthProblems(path: String, clean: List<String>, extension: String): List<String> {
            val pattern = if (extension == "java") JAVA_METHOD_DECL else KOTLIN_FUN_DECL
            val problems = mutableListOf<String>()
            clean.forEachIndexed { index, line ->
                if (extension != "java" && TYPE_DECL_LINE.containsMatchIn(line)) return@forEachIndexed
                val match = pattern.find(line) ?: return@forEachIndexed
                val name = match.groupValues[1]
                val openLine = findFunctionBodyStartLine(clean, index, match.range.last) ?: return@forEachIndexed
                val endLine = findClosingBraceLine(clean, openLine)
                val span = endLine - index
                if (span > MAX_FUNCTION_LINES) {
                    val ratchet = LEGACY_LONG_FUNCTIONS["$path::$name"]
                    if (ratchet == null) {
                        problems += "$path:${index + 1}: function $name spans $span lines, above $MAX_FUNCTION_LINES"
                    } else if (span > ratchet) {
                        problems += "$path:${index + 1}: legacy function $name grew to $span lines (ratchet $ratchet; split to <= $MAX_FUNCTION_LINES)"
                    }
                }
            }
            return problems
        }

        private fun findFunctionBodyStartLine(clean: List<String>, startLine: Int, openParenCol: Int): Int? {
            var lineIdx = startLine
            var col = openParenCol
            var paren = 0
            while (lineIdx < clean.size) {
                val text = clean[lineIdx]
                while (col < text.length) {
                    if (text[col] == '(') paren++
                    else if (text[col] == ')' && --paren == 0) return locateBodyBraceAfterParams(clean, lineIdx, col + 1)
                    col++
                }
                lineIdx++
                col = 0
            }
            return null
        }

        private fun locateBodyBraceAfterParams(clean: List<String>, paramEndLine: Int, colAfterParen: Int): Int? {
            val rest = clean[paramEndLine].substring(colAfterParen)
            if (';' in rest) return null
            val braceIdx = rest.indexOf('{')
            val eqIdx = rest.indexOf('=')
            if (braceIdx >= 0 && (eqIdx < 0 || braceIdx < eqIdx)) return paramEndLine
            if (eqIdx >= 0) return null
            val nextLine = paramEndLine + 1
            if (nextLine < clean.size) {
                val trimmed = clean[nextLine].trimStart()
                if ((trimmed.startsWith("{") || trimmed.startsWith("where ")) && '{' in trimmed) return nextLine
            }
            return null
        }

        private fun findClosingBraceLine(clean: List<String>, openLine: Int): Int {
            var depth = clean[openLine].count { it == '{' } - clean[openLine].count { it == '}' }
            var end = openLine + 1
            while (end < clean.size && depth > 0) {
                depth += clean[end].count { it == '{' } - clean[end].count { it == '}' }
                end++
            }
            return end
        }

        private fun lineNumberAt(text: String, offset: Int): Int =
            text.substring(0, offset.coerceAtMost(text.length)).count { it == '\n' } + 1
    }
}
