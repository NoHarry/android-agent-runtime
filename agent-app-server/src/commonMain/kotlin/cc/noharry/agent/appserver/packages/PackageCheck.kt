package cc.noharry.agent.appserver.packages

import cc.noharry.agent.appserver.protocol.PackageChange
import cc.noharry.agent.appserver.protocol.PackageContents
import cc.noharry.agent.appserver.protocol.PackageHost
import cc.noharry.agent.appserver.protocol.PackageMcpServer
import cc.noharry.agent.appserver.protocol.PackagePermissions
import cc.noharry.agent.appserver.protocol.PackageProblem
import cc.noharry.agent.appserver.protocol.PackagePublisher
import cc.noharry.agent.appserver.protocol.PackageRefusal
import cc.noharry.agent.appserver.protocol.PackageSecret
import cc.noharry.agent.appserver.protocol.PackageSkill
import cc.noharry.agent.appserver.protocol.PackageTool
import cc.noharry.agent.appserver.protocol.PackageView
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okio.ByteString.Companion.toByteString

/** Platform check: whether [encoded] is a valid ECDSA P-256 SubjectPublicKeyInfo (DER, uncompressed point). */
internal expect fun isValidPublisherKey(encoded: ByteArray): Boolean

/** Platform check: whether [signature] is a valid SHA256withECDSA signature by [encodedKey] over [payload]. */
internal expect fun verifyEcdsaP256Signature(encodedKey: ByteArray, payload: ByteArray, signature: ByteArray): Boolean

/** Platform check: validates a package skill's SKILL.md content. */
internal expect fun validatePackageSkill(text: String): SkillValidationResult

/** Minimal result of validating a package's SKILL.md. */
internal data class SkillValidationResult(val name: String?, val errorCode: String?)

/**
 * signature.json: the SHA-256 of every other file ([digests], by path) and, when signed, the publisher's ECDSA P-256
 * key ([publicKey], DER SubjectPublicKeyInfo naming the curve, point uncompressed) and its SHA-256 signature over
 * [signedPayload] of the digests. Keys and signatures are hex. Unsigned, it has the digests alone.
 */
internal class PackageSignature(
    val digests: Map<String, String>,
    val publicKey: ByteArray? = null,
    val signature: ByteArray? = null,
) {
    /** The file as written: unsigned when there is no key. */
    fun toJson(): String = buildJsonObject {
        put(KEY_FORMAT, PackageFormat.FORMAT)
        if (publicKey != null && signature != null) {
            put(KEY_ALGORITHM, ALGORITHM)
            put(KEY_PUBLIC_KEY, publicKey.toHex())
        }
        put(KEY_DIGESTS, JsonObject(digests.entries.sortedBy { it.key }.associate { it.key to JsonPrimitive(it.value) }))
        signature?.let { put(KEY_SIGNATURE, it.toHex()) }
    }.toString()

    companion object {
        fun parse(text: String): PackageSignature {
            val root = try {
                Json.parseToJsonElement(text) as? JsonObject
            } catch (_: SerializationException) {
                null
            } ?: refuse(PackageProblem.BAD_SIGNATURE_FILE, "not a JSON object")
            if ((root[KEY_FORMAT] as? JsonPrimitive)?.intOrNull != PackageFormat.FORMAT) refuse(PackageProblem.BAD_SIGNATURE_FILE, KEY_FORMAT)
            (root.keys - KNOWN_KEYS).firstOrNull()?.let { refuse(PackageProblem.BAD_SIGNATURE_FILE, it) }
            val digests = (root[KEY_DIGESTS] as? JsonObject)?.mapValues { (path, digest) ->
                (digest as? JsonPrimitive)?.takeIf { it.isString && DIGEST.matches(it.content) }?.content
                    ?: refuse(PackageProblem.BAD_SIGNATURE_FILE, path)
            } ?: refuse(PackageProblem.BAD_SIGNATURE_FILE, KEY_DIGESTS)
            val signed = listOf(KEY_ALGORITHM, KEY_PUBLIC_KEY, KEY_SIGNATURE).map { root.text(it) }
            if (signed.all { it == null }) return PackageSignature(digests)
            val (algorithm, key, signature) = signed
            if (algorithm != ALGORITHM || key == null || signature == null) refuse(PackageProblem.BAD_SIGNATURE_FILE, KEY_ALGORITHM)
            return PackageSignature(
                digests,
                key.hexBytes() ?: refuse(PackageProblem.BAD_SIGNATURE_FILE, KEY_PUBLIC_KEY),
                signature.hexBytes() ?: refuse(PackageProblem.BAD_SIGNATURE_FILE, KEY_SIGNATURE),
            )
        }

        private fun JsonObject.text(key: String): String? =
            this[key]?.let { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content ?: refuse(PackageProblem.BAD_SIGNATURE_FILE, key) }

        private const val KEY_FORMAT = "format"
        private const val KEY_ALGORITHM = "algorithm"
        private const val KEY_PUBLIC_KEY = "publicKey"
        private const val KEY_DIGESTS = "digests"
        private const val KEY_SIGNATURE = "signature"
        private val KNOWN_KEYS = setOf(KEY_FORMAT, KEY_ALGORITHM, KEY_PUBLIC_KEY, KEY_DIGESTS, KEY_SIGNATURE)
        private val DIGEST = Regex("[0-9a-f]{64}")
        const val ALGORITHM = "ecdsa-p256-sha256"
    }
}

/** Which publishers the host vouches for ([trustedPublishers], public keys as hex), and whether it takes unsigned packages. */
internal class PackageTrust(trustedPublishers: Collection<String> = emptyList(), val allowUnsigned: Boolean = false) {
    private val keys = trustedPublishers.map { key ->
        requireNotNull(normalizedKeyHex(key)) { "A trusted publisher's key is not an ECDSA P-256 public key (hex of its DER encoding)." }
    }.toSet()

    fun trusts(key: String?): Boolean = key != null && key in keys
}

/** What a publisher signs: a fixed first line, then `<sha256>  <path>` per file in path order, each line ending in \n. */
internal fun signedPayload(digests: Map<String, String>): ByteArray =
    (PAYLOAD_HEADER + digests.entries.sortedBy { it.key }.joinToString("") { (path, digest) -> "$digest  $path\n" }).encodeToByteArray()

/**
 * Checks [files] against [signature]: the digests name exactly the files but signature.json, each matches, and a
 * signed one verifies with its key. Returns the publisher's key as hex of its DER encoding, or null when unsigned.
 */
internal fun verifyPackageSignature(files: Map<String, ByteArray>, signature: PackageSignature): String? {
    val listed = files.keys - PackageFormat.SIGNATURE
    (listed - signature.digests.keys).firstOrNull()?.let { refuse(PackageProblem.DIGEST_MISMATCH, "$it is not listed") }
    (signature.digests.keys - listed).firstOrNull()?.let { refuse(PackageProblem.DIGEST_MISMATCH, "$it is missing") }
    listed.firstOrNull { sha256Hex(files.getValue(it)) != signature.digests[it] }?.let { refuse(PackageProblem.DIGEST_MISMATCH, it) }
    val encoded = signature.publicKey ?: return null
    val rawSignature = signature.signature ?: refuse(PackageProblem.BAD_SIGNATURE)
    if (!isValidPublisherKey(encoded)) refuse(PackageProblem.BAD_SIGNATURE, "not an ECDSA P-256 key")
    if (!verifyEcdsaP256Signature(encoded, signedPayload(signature.digests), rawSignature)) refuse(PackageProblem.BAD_SIGNATURE)
    return encoded.toHex()
}

/**
 * Checks the fixed DER SubjectPublicKeyInfo framing for ECDSA P-256 with an uncompressed 65-byte point (91 bytes total).
 */
internal fun isP256SpkiStructure(encoded: ByteArray): Boolean {
    val header = P256_KEY_HEADER
    return encoded.size == header.size + P256_POINT_BYTES &&
        encoded.copyOfRange(0, header.size).contentEquals(header) &&
        encoded[header.size] == UNCOMPRESSED_POINT
}

/** A host's trusted key as hex, as the server writes a package's (lower case), or null when it is not a publisher's key. */
internal fun normalizedKeyHex(hex: String): String? =
    hex.trim().lowercase().hexBytes()?.takeIf(::isValidPublisherKey)?.toHex()

/** The short name of a key a person can compare: the first 16 bytes of its SHA-256, in groups. */
internal fun keyFingerprint(keyHex: String): String =
    sha256Hex(keyHex.hexBytes() ?: ByteArray(0)).take(FINGERPRINT_CHARS).chunked(FINGERPRINT_GROUP).joinToString(":")

internal fun sha256Hex(bytes: ByteArray): String = bytes.toByteString().sha256().hex()

internal fun ByteArray.toHex(): String {
    val out = CharArray(size * 2)
    for (i in indices) {
        val value = this[i].toInt() and BYTE_MASK
        out[i * 2] = HEX_CHARS[value ushr 4]
        out[i * 2 + 1] = HEX_CHARS[value and 0x0F]
    }
    return out.concatToString()
}

internal fun String.hexBytes(): ByteArray? {
    if (length % 2 != 0 || !all { it in '0'..'9' || it in 'a'..'f' }) return null
    return ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(HEX_RADIX).toByte() }
}

/**
 * A package that passed every check: its [manifest], all its [files] (signature.json among them when it came with
 * one), the [digests] of all but signature.json, and its publisher's key ([publisherKey], hex of its DER encoding),
 * null when it is unsigned.
 */
internal class CheckedPackage(
    val manifest: PackageManifest,
    val files: Map<String, ByteArray>,
    val digests: Map<String, String>,
    val publisherKey: String?,
) {
    val signed: Boolean get() = publisherKey != null

    /** signature.json as it is installed: the package's own, or the digests alone for one that came without. */
    fun signatureFile(): ByteArray = files[PackageFormat.SIGNATURE] ?: PackageSignature(digests).toJson().encodeToByteArray()

    /** The text of [path], which the checks found to be UTF-8. */
    fun text(path: String): String = packageText(path, files.getValue(path))

    /** rules.md's lines, without blank ones. */
    fun ruleLines(): List<String> = manifest.rules?.let { text(it).lines().map(String::trimEnd).filter(String::isNotBlank) }.orEmpty()

    /** A skill's SKILL.md. */
    fun skillText(skill: ManifestSkill): String = text("${skill.path}/${PackageFormat.SKILL_FILE}")

    /** A tool's script. */
    fun scriptText(tool: ManifestTool): String = text(tool.script)
}

/**
 * The checks of a package's [files] (from its zip, or read again from where it is installed): digests and signature
 * first, then the manifest, then what the manifest names. Unsigned and without signature.json, its digests are its own.
 */
internal fun checkPackage(files: Map<String, ByteArray>, serverVersion: String = PackageFormat.SERVER_VERSION): CheckedPackage {
    val manifestBytes = files[PackageFormat.MANIFEST] ?: refuse(PackageProblem.NO_MANIFEST)
    val signature = files[PackageFormat.SIGNATURE]?.let { PackageSignature.parse(packageText(PackageFormat.SIGNATURE, it)) }
        ?: PackageSignature(files.mapValues { sha256Hex(it.value) })
    val key = verifyPackageSignature(files, signature)
    val manifest = parseManifest(packageText(PackageFormat.MANIFEST, manifestBytes), serverVersion)
    checkPackageContents(manifest, files)
    return CheckedPackage(manifest, files, signature.digests, key)
}

/**
 * What the manifest names is there and as the format says: each skill's SKILL.md, rules.md within its cap, each
 * tool's script (and no script that no tool names), the rest.
 */
internal fun checkPackageContents(manifest: PackageManifest, files: Map<String, ByteArray>) {
    manifest.tools.firstOrNull { it.script !in files }?.let { refuse(PackageProblem.BAD_TOOL, "${it.script} is missing") }
    val named = manifest.tools.map { it.script }.toSet()
    files.keys.firstOrNull { it.startsWith(PackageFormat.SCRIPTS_DIR) && it !in named }?.let { refuse(PackageProblem.CARRIES_SCRIPTS, "$it: no tool names it") }
    manifest.skills.forEach { skill ->
        val path = "${skill.path}/${PackageFormat.SKILL_FILE}"
        val text = files[path]?.let { packageText(path, it) } ?: refuse(PackageProblem.BAD_SKILL, "$path is missing")
        val check = validatePackageSkill(text)
        if (check.errorCode != null) refuse(PackageProblem.BAD_SKILL, "$path: ${check.errorCode}")
        if (check.name != skill.name) refuse(PackageProblem.BAD_SKILL, "$path names ${check.name}")
    }
    manifest.rules?.let { path ->
        val text = files[path]?.let { packageText(path, it) } ?: refuse(PackageProblem.BAD_RULES, "$path is missing")
        val lines = text.trimEnd().lines()
        if (lines.size > PackageFormat.MAX_RULE_LINES || text.trimEnd().length > PackageFormat.MAX_RULE_CHARS) {
            refuse(PackageProblem.BAD_RULES, "${lines.size} lines, ${text.trimEnd().length} characters")
        }
    }
    manifest.icon?.let { path ->
        val icon = files[path] ?: refuse(PackageProblem.BAD_MANIFEST, "$path is missing")
        if (icon.size > PackageFormat.MAX_ICON_BYTES) refuse(PackageProblem.TOO_LARGE, path)
    }
}

/** Pure-Kotlin SKILL.md frontmatter and body validator for JVM and iOS targets. */
internal fun validatePackageSkillCommon(text: String): SkillValidationResult {
    if (text.isBlank()) return SkillValidationResult(null, "SKILLS_CHECK_EMPTY")
    val normalized = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').trimEnd() + "\n"
    if (normalized.encodeToByteArray().size > MAX_SKILL_BYTES) return SkillValidationResult(null, "SKILLS_CHECK_TOO_BIG")
    val lines = normalized.lines()
    if (lines.first().trimEnd() != SKILL_FENCE) return SkillValidationResult(null, "SKILLS_CHECK_FIRST_LINE")
    val close = lines.drop(1).indexOfFirst { it.trimEnd() == SKILL_FENCE }.takeIf { it >= 0 }?.plus(1)
        ?: return SkillValidationResult(null, "SKILLS_CHECK_UNCLOSED")
    val fields = parseSkillHeaderFields(lines.subList(1, close)) ?: return SkillValidationResult(null, "SKILLS_CHECK_NOT_FIELD")
    val name = fields["name"]?.let(::stripSkillQuotes)?.takeIf { SKILL_NAME_PATTERN.matches(it) }
        ?: return SkillValidationResult(null, "SKILLS_CHECK_NO_NAME")
    val description = fields["description"]?.let(::stripSkillQuotes)
    if (description.isNullOrBlank()) return SkillValidationResult(name, "SKILLS_CHECK_NO_DESCRIPTION")
    if (lines.drop(close + 1).all(String::isBlank)) return SkillValidationResult(name, "SKILLS_CHECK_EMPTY_BODY")
    return SkillValidationResult(name, null)
}

private fun parseSkillHeaderFields(header: List<String>): Map<String, String>? {
    val fields = linkedMapOf<String, String>()
    var nested = false
    for (line in header) {
        when {
            line.isBlank() || line.trimStart().startsWith("#") -> Unit
            line.first().isWhitespace() -> if (!nested) return null
            else -> {
                val match = SKILL_FIELD_PATTERN.matchEntire(line) ?: return null
                val (key, value) = match.destructured
                if (key in fields) return null
                fields[key] = value.trim()
                nested = value.isBlank()
            }
        }
    }
    return fields
}

private fun stripSkillQuotes(value: String): String? {
    if (value.startsWith('\'')) return null
    return if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) value.substring(1, value.length - 1).trim() else value
}

/**
 * The values [manifest]'s secrets take: those [given] (named by it, not empty, not too long, no line breaks), else those
 * [kept] from the version installed before; every one it asks for is needed. A refusal names a secret, never a value.
 */
internal fun secretValues(manifest: PackageManifest, given: Map<String, String>, kept: Map<String, String>): Map<String, String> {
    val names = manifest.secrets.map { it.name }.toSet()
    given.keys.firstOrNull { it !in names }?.let { refuse(PackageProblem.BAD_SECRET, it) }
    given.forEach { (name, value) ->
        if (value.isEmpty() || value.length > MAX_SECRET_CHARS || value.any { it.isISOControl() }) refuse(PackageProblem.BAD_SECRET, name)
    }
    return manifest.secrets.associate { secret ->
        secret.name to (given[secret.name] ?: kept[secret.name] ?: refuse(PackageProblem.MISSING_SECRET, secret.name))
    }
}

/**
 * What [view] (the new version) asks for or brings that [old] (the installed one, null when unreadable) did not; a
 * tool is new when its name is, when it asked before and does not now, or when it asks for more time than before (as
 * asked, whatever the host holds it to).
 */
internal fun changeOf(fromVersion: String, old: PackageManifest?, view: PackageView): PackageChange {
    val hosts = old?.network.orEmpty().toSet()
    val secrets = old?.secrets.orEmpty().map { it.name }.toSet()
    val servers = old?.mcpServers.orEmpty().map { it.id to it.host }.toSet()
    val skills = old?.let { manifest -> manifest.skills.map { scopedSkillName(manifest.id, it.name) } }.orEmpty().toSet()
    val hostTools = old?.hostTools.orEmpty().toSet()
    val oldTools = old?.tools.orEmpty().associateBy { it.name }
    return PackageChange(
        fromVersion = fromVersion,
        network = view.permissions.network.filter { it.host !in hosts },
        secrets = view.permissions.secrets.filter { it.name !in secrets },
        mcpServers = view.contents.mcpServers.filter { (it.id to it.host) !in servers },
        skills = view.contents.skills.filter { it.name !in skills },
        hostTools = view.permissions.hostTools.filter { it !in hostTools },
        // An update is signed by the same key, so trust is the same: a tool that did not say it only reads asked.
        tools = view.contents.tools.filter { tool ->
            oldTools[tool.name]?.let { prev -> (!prev.readOnly && !tool.asks) || tool.timeoutSeconds > prev.timeoutSeconds } ?: true
        },
    )
}

/** A package's skill as the model reads it: one path segment, the package's id before it. */
internal fun scopedSkillName(id: String, skill: String): String = "$id$SKILL_SEPARATOR$skill"

/**
 * What a client shows of an installed package; with no [manifest] (it never checked), what the record knows. Its
 * script tools' time is shown as asked and as it runs under the host's [maxScriptSeconds].
 */
internal fun packageView(
    record: PackageRecord,
    manifest: PackageManifest?,
    ruleLines: Int,
    trusted: Boolean,
    secretsSet: Set<String>,
    damage: PackageException?,
    maxScriptSeconds: Int = DEFAULT_MAX_SCRIPT_SECONDS,
): PackageView {
    val key = record.publisherKey
    val base = PackageView(
        id = record.id,
        name = manifest?.name ?: record.id,
        version = record.version,
        publisher = PackagePublisher(manifest?.publisher.orEmpty(), key, key?.let(::keyFingerprint), trusted),
        unsigned = key == null,
        damaged = damage != null,
        damage = damage?.let { PackageRefusal(it.problem, it.detail) },
    )
    manifest ?: return base
    return base.copy(
        description = manifest.description,
        permissions = permissionsOf(manifest, secretsSet),
        contents = contentsOf(record.id, manifest, ruleLines, trusted, maxScriptSeconds),
    )
}

internal fun permissionsOf(manifest: PackageManifest, secretsSet: Set<String>): PackagePermissions = PackagePermissions(
    network = manifest.network.map { PackageHost(it, hostReach(it)) },
    secrets = manifest.secrets.map { PackageSecret(it.name, it.label, it.name in secretsSet) },
    hostTools = manifest.hostTools,
)

internal fun contentsOf(id: String, manifest: PackageManifest, ruleLines: Int, trusted: Boolean, maxScriptSeconds: Int): PackageContents = PackageContents(
    skills = manifest.skills.map { PackageSkill(scopedSkillName(id, it.name), it.preload && trusted) },
    mcpServers = manifest.mcpServers.map { PackageMcpServer(it.id, it.label, it.host, it.reach) },
    ruleLines = ruleLines,
    tools = manifest.tools.map { tool ->
        PackageTool(
            name = tool.name,
            description = tool.description,
            readOnly = tool.readOnly,
            asks = scriptToolAsks(tool, trusted),
            timeoutSeconds = tool.timeoutSeconds,
            effectiveTimeoutSeconds = scriptToolSeconds(tool, maxScriptSeconds),
        )
    },
)

/**
 * Whether a call of [tool] waits for the person's yes: unless it says it only reads and its publisher is trusted (an
 * unknown publisher's word that a tool only reads is not taken).
 */
internal fun scriptToolAsks(tool: ManifestTool, trusted: Boolean): Boolean = !(tool.readOnly && trusted)

private const val PAYLOAD_HEADER = "agentplugin-signature-1\n"
private const val FINGERPRINT_CHARS = 32
private const val FINGERPRINT_GROUP = 4
private const val BYTE_MASK = 0xFF
private const val HEX_RADIX = 16
private const val HEX_CHARS = "0123456789abcdef"
private const val MAX_SECRET_CHARS = 4096
private const val MAX_SKILL_BYTES = 64 * 1024
private const val SKILL_FENCE = "---"
private const val SKILL_SEPARATOR = ":"
private val SKILL_FIELD_PATTERN = Regex("""([A-Za-z][A-Za-z0-9_-]*):(.*)""")
private val SKILL_NAME_PATTERN = Regex("""[a-z0-9]+(?:-[a-z0-9]+)*""")

/**
 * The fixed start of a P-256 key's SubjectPublicKeyInfo: SEQUENCE, AlgorithmIdentifier (id-ecPublicKey, prime256v1),
 * then a BIT STRING of 66 bytes (no unused bits) holding the point.
 */
private val P256_KEY_HEADER = checkNotNull("3059301306072a8648ce3d020106082a8648ce3d030107034200".hexBytes())

/** An uncompressed point: 0x04, then X and Y of 32 bytes each. */
private const val P256_POINT_BYTES = 65
private const val UNCOMPRESSED_POINT: Byte = 0x04
