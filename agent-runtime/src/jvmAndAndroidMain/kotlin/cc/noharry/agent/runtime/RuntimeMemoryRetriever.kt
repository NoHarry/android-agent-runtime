package cc.noharry.agent.runtime

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

import cc.noharry.agent.kernel.core.memory.*

import cc.noharry.agent.kernel.core.loop.RuntimeMemoryMatchSummary
import cc.noharry.agent.kernel.core.trace.PreparationTimings
/** A relevance-scored lesson selected for the current request. */
internal data class RuntimeMemoryMatch(
    val lesson: RuntimeLesson,
    val relevanceScore: Float,
    val matchedDomains: Set<String>,
)

/** Bounded memory output safe for optional current-catalog prewarming. */
internal data class RuntimeMemorySelection(
    val matches: List<RuntimeMemoryMatch>,
    val capabilityQueries: List<String>,
    val maxPreactivatedTools: Int,
) {
    val lessons: List<RuntimeLesson> = matches.map { it.lesson }

    fun loopMatchSummaries(): List<RuntimeMemoryMatchSummary> =
        matches.map { RuntimeMemoryMatchSummary(it.lesson.id, it.relevanceScore, it.matchedDomains.sorted()) }
}

/**
 * Selects only explicitly prewarm-eligible lessons that are relevant to the
 * current request. Legacy and query-only lessons deliberately return no match.
 */
@ExperimentalAgentRuntimeApi
class RuntimeMemoryRetriever @JvmOverloads constructor(
    /** How many lessons reach a run and which count, also for learning them ([RuntimeMemoryPolicy]). */
    val policy: RuntimeMemoryPolicy = RuntimeMemoryPolicy(),
    /** What requests and lessons are about ([MemoryTopic]); a request on none is matched by its words alone. */
    topics: List<MemoryTopic> = MemoryTopic.DEFAULTS,
) {
    private val topics: List<MemoryTopic> = topics.toList()

    internal fun retrieve(
        requestText: String, lessons: List<RuntimeLesson>, timings: PreparationTimings? = null,
    ): RuntimeMemorySelection {
        if (policy.maxRetrievedLessons <= 0) return emptySelection()
        val eligible = lessons.filter { it.isPrewarmEligible() }
        if (eligible.isEmpty()) return emptySelection()
        val started = System.nanoTime()
        val request = retrievalProfile(requestText, topics)
        timings?.add("retrievalProfileMs", System.nanoTime() - started)
        if (request.isEmpty()) return emptySelection()
        val ranked = eligible.asSequence()
            .mapNotNull { lesson -> relevanceMatch(request, lesson) }
            .sortedWith(memoryMatchOrder())
            .toList()
        val selected = selectDomainDiverse(ranked)
        return RuntimeMemorySelection(
            matches = selected,
            capabilityQueries = relevantCapabilityQueries(request, selected),
            maxPreactivatedTools = policy.maxPreactivatedTools.coerceAtLeast(0),
        )
    }

    private fun RuntimeLesson.isPrewarmEligible(): Boolean =
        mode == RuntimeLessonMode.PREWARM_ELIGIBLE &&
            confidence >= policy.minPrewarmConfidence &&
            evidenceRunKeys.size >= policy.minPrewarmHitCount

    private fun relevanceMatch(request: RetrievalProfile, lesson: RuntimeLesson): RuntimeMemoryMatch? {
        val lessonProfile = retrievalProfile(lessonSearchText(lesson), topics)
        val domains = request.domains.intersect(lessonProfile.domains)
        val score = relevanceScore(request, lessonProfile, domains)
        if (score < policy.minRelevanceScore) return null
        return RuntimeMemoryMatch(
            lesson = lesson,
            relevanceScore = score,
            matchedDomains = domains.mapTo(linkedSetOf()) { it.name },
        )
    }

    private fun selectDomainDiverse(ranked: List<RuntimeMemoryMatch>): List<RuntimeMemoryMatch> {
        val selected = mutableListOf<RuntimeMemoryMatch>()
        val coveredDomains = linkedSetOf<String>()
        for (match in ranked) {
            if (selected.size >= policy.maxRetrievedLessons) break
            if (match.matchedDomains.isNotEmpty() && coveredDomains.containsAll(match.matchedDomains)) continue
            selected += match
            coveredDomains += match.matchedDomains
        }
        return selected
    }

    private fun relevantCapabilityQueries(
        request: RetrievalProfile,
        selected: List<RuntimeMemoryMatch>,
    ): List<String> {
        val ranked = selected.asSequence()
            .flatMap { memoryCapabilityQueries(listOf(it.lesson)).asSequence() }
            .distinct()
            .mapNotNull { query -> query.relevanceTo(request) }
            .sortedWith(scoredCapabilityQueryOrder())
            .toList()
        val queries = mutableListOf<String>()
        val coveredDomains = linkedSetOf<MemoryTopic>()
        for (candidate in ranked) {
            if (queries.size >= policy.maxPreactivatedTools.coerceAtLeast(0)) break
            if (candidate.matchedDomains.isNotEmpty() && coveredDomains.containsAll(candidate.matchedDomains)) continue
            queries += candidate.query
            coveredDomains += candidate.matchedDomains
        }
        return queries
    }

    private fun String.relevanceTo(request: RetrievalProfile): ScoredCapabilityQuery? {
        val profile = retrievalProfile(this, topics)
        val matchedDomains = request.domains.intersect(profile.domains)
        val score = relevanceScore(request, profile, matchedDomains)
        return takeIf { score >= policy.minRelevanceScore }
            ?.let {
                ScoredCapabilityQuery(
                    query = it,
                    score = score,
                    specificity = profile.tokens.size,
                    matchedDomains = matchedDomains,
                )
            }
    }

    private fun emptySelection(): RuntimeMemorySelection = RuntimeMemorySelection(
        matches = emptyList(),
        capabilityQueries = emptyList(),
        maxPreactivatedTools = policy.maxPreactivatedTools.coerceAtLeast(0),
    )
}

private data class ScoredCapabilityQuery(
    val query: String,
    val score: Float,
    val specificity: Int,
    val matchedDomains: Set<MemoryTopic>,
)

private fun scoredCapabilityQueryOrder(): Comparator<ScoredCapabilityQuery> =
    compareByDescending<ScoredCapabilityQuery> { it.score }
        .thenByDescending { it.specificity }

internal data class RetrievalProfile(
    val tokens: Set<String>,
    val domains: Set<MemoryTopic>,
) {
    fun isEmpty(): Boolean = tokens.isEmpty() && domains.isEmpty()
}

/**
 * A topic requests and lessons are matched on: any of its strong terms in a text, or two of its weak terms, puts the
 * text on it, unless the term only appears inside one of its excluded phrases (「路线图」 is no route). Terms are read as
 * the text is (lower case, punctuation as spaces: "Wi-Fi" is "wi fi"); a term of ASCII letters and digits matches a whole
 * word, any other term anywhere in the text. [name] is how matches name the topic, in lower case.
 */
@ExperimentalAgentRuntimeApi
class MemoryTopic(
    name: String,
    strongTerms: Set<String>,
    weakTerms: Set<String> = emptySet(),
    excludedPhrases: Set<String> = emptySet(),
) {
    val name: String = name.trim().lowercase()
    val strongTerms: Set<String> = strongTerms.normalizedTerms()
    val weakTerms: Set<String> = weakTerms.normalizedTerms()
    val excludedPhrases: Set<String> = excludedPhrases.normalizedTerms()

    init {
        require(this.name.isNotEmpty()) { "A memory topic needs a name" }
    }

    internal fun matches(normalized: String, tokens: Set<String>): Boolean {
        if (strongTerms.any { normalized.containsDomainTerm(it, tokens, excludedPhrases) }) {
            return true
        }
        val weakMatches = weakTerms.count { normalized.containsDomainTerm(it, tokens, excludedPhrases) }
        return weakMatches >= MIN_WEAK_DOMAIN_TERM_MATCHES
    }

    companion object {
        /** No product-specific topics are enabled by default; hosts supply their own vocabulary. */
        val DEFAULTS: List<MemoryTopic> = emptyList()
    }
}

internal fun retrievalProfile(value: String, topics: List<MemoryTopic>): RetrievalProfile {
    val tokens = linkedSetOf<String>()
    val normalized = scanRetrievalText(value, tokens, normalize = topics.isNotEmpty())
    if (topics.isEmpty()) return RetrievalProfile(tokens, emptySet())
    val domains = topics.filterTo(linkedSetOf()) { topic -> topic.matches(normalized, tokens) }
    return RetrievalProfile(tokens = tokens, domains = domains)
}

/** What a lesson did, in its capability words: its scene is the host's label for every request, not what this one asked. */
private fun lessonSearchText(lesson: RuntimeLesson): String = memoryCapabilityQueries(listOf(lesson)).joinToString(" ")

private fun relevanceScore(
    request: RetrievalProfile,
    lesson: RetrievalProfile,
    matchedDomains: Set<MemoryTopic>,
): Float {
    // Probe the request's index from the short lesson. Copying the request for each intersection
    // previously made both allocation and work grow with request length times candidate count.
    val shared = lesson.tokens.filter { it in request.tokens }
    val denominator = minOf(request.tokens.size, lesson.tokens.size)
    val lexical = if (denominator == 0) 0f else shared.size.toFloat() / denominator
    // A request outside the known topics: the words alone decide, and must mostly agree.
    if (request.domains.isEmpty()) {
        val specific = shared.count { it !in GENERIC_WORDS }
        return if (lesson.domains.isEmpty() && specific >= MIN_SHARED_WORDS_WITHOUT_TOPIC) lexical else 0f
    }
    if (matchedDomains.isEmpty() || lesson.domains.isEmpty()) return 0f
    val coverage = matchedDomains.size.toFloat() / request.domains.size
    val precision = matchedDomains.size.toFloat() / lesson.domains.size
    return DOMAIN_COVERAGE_WEIGHT * coverage + DOMAIN_PRECISION_WEIGHT * precision + LEXICAL_WEIGHT * lexical
}

private fun String.containsDomainTerm(
    term: String,
    tokens: Set<String>,
    excludedPhrases: Set<String>,
): Boolean =
    if (term.all { it.isLetterOrDigit() && it.code < ASCII_LIMIT }) {
        term in tokens
    } else {
        contains(term) && excludedPhrases.none { phrase -> phrase.contains(term) && contains(phrase) }
    }

private fun Set<String>.normalizedTerms(): Set<String> =
    mapNotNullTo(linkedSetOf()) { term -> normalizeRetrievalText(term).takeIf(String::isNotEmpty) }

private fun normalizeRetrievalText(value: String): String =
    scanRetrievalText(value, tokens = null, normalize = true)

/** Script changes split tokens but do not insert spaces into phrases. Only topic matching needs the full text. */
private fun scanRetrievalText(value: String, tokens: MutableSet<String>?, normalize: Boolean): String {
    val normalized = if (normalize) StringBuilder(value.length) else null
    val word = StringBuilder()
    var space = false
    var han = false
    var hasSigma = false
    fun flush() {
        if (word.isEmpty()) return
        val token = if (hasSigma) word.toString().lowercase() else word.toString()
        if (tokens != null && token !in RETRIEVAL_STOP_WORDS) tokens.add(token)
        if (space && normalized != null && normalized.isNotEmpty()) normalized.append(' ')
        normalized?.append(token)
        word.setLength(0)
        space = false
        hasSigma = false
    }
    var index = 0
    var camelPrefix = false
    while (index < value.length) {
        val code = value.codePointAt(index)
        index += Character.charCount(code)
        val upper = code in 'A'.code..'Z'.code
        val lowerOrDigit = code in 'a'.code..'z'.code || code in '0'.code..'9'.code
        val separator = !upper && !lowerOrDigit && (code < ASCII_LIMIT || !isRetrievalLetterOrNumber(code))
        val nextHan = code >= 0x3005 && isHanWordCharacter(code)
        val camel = camelPrefix && upper
        camelPrefix = lowerOrDigit
        if (separator || camel || nextHan != han) flush()
        if (separator || camel) space = true
        if (separator) continue
        han = nextHan
        if (code == 'Σ'.code) {
            // Lowercase the whole word to preserve context-sensitive final sigma.
            hasSigma = true
            word.append('Σ')
        } else {
            if (lowerOrDigit) word.append(code.toChar()) else word.appendCodePoint(Character.toLowerCase(code))
            if (code == 'İ'.code) {
                // Full lowercase produces i + a combining dot, which separates words.
                flush()
                space = true
            }
        }
    }
    flush()
    return normalized?.toString().orEmpty()
}

private fun isRetrievalLetterOrNumber(code: Int): Boolean =
    Character.isLetterOrDigit(code) || Character.getType(code) == Character.LETTER_NUMBER.toInt() ||
        Character.getType(code) == Character.OTHER_NUMBER.toInt()

// Han letters and numbers, including supplementary ideographs. UnicodeScript requires Android API 24.
private fun isHanWordCharacter(code: Int): Boolean = when (code) {
    0x3005, 0x3007, in 0x3021..0x3029, in 0x3038..0x303B, 0x16FE3,
    in 0x3400..0x4DBF, in 0x4E00..0x9FFF, in 0xF900..0xFAFF,
    in 0x20000..0x2EE5F, in 0x2F800..0x2FA1F, in 0x30000..0x33FFF -> true
    else -> false
}

private fun memoryMatchOrder(): Comparator<RuntimeMemoryMatch> =
    compareByDescending<RuntimeMemoryMatch> { it.relevanceScore }
        .thenByDescending { it.lesson.confidence }
        .thenByDescending { it.lesson.hitCount }
        .thenByDescending { it.lesson.lastValidatedAtEpochMillis }

/** Words too common in tool names and requests to tie a request to a lesson without a topic. */
private val GENERIC_WORDS = setOf(
    "turn", "on", "off", "get", "open", "close", "list", "show", "my", "me", "is", "it", "in", "at", "what", "how",
    "please", "can", "you", "i", "new", "all", "info", "data", "status", "check", "car", "app", "do", "make",
)
private val RETRIEVAL_STOP_WORDS = setOf(
    "a", "an", "and", "capability", "efficient", "for", "hints", "observed", "of", "plan", "search", "set", "the", "to",
)
private const val DOMAIN_COVERAGE_WEIGHT = 0.5f
private const val DOMAIN_PRECISION_WEIGHT = 0.3f
private const val LEXICAL_WEIGHT = 0.2f
private const val ASCII_LIMIT = 128
private const val MIN_WEAK_DOMAIN_TERM_MATCHES = 2
private const val MIN_SHARED_WORDS_WITHOUT_TOPIC = 2
