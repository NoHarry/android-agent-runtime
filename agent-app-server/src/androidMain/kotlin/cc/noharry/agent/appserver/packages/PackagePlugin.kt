package cc.noharry.agent.appserver.packages

import android.util.Log
import cc.noharry.agent.appserver.http.appServerHttpClient
import cc.noharry.agent.appserver.mcp.PluginMcpServers
import cc.noharry.agent.appserver.protocol.PackageProblem
import cc.noharry.agent.appserver.protocol.PackagePublisher
import cc.noharry.agent.appserver.protocol.PackageRefusal
import cc.noharry.agent.appserver.protocol.PackageView
import cc.noharry.agent.appserver.protocol.PluginSource
import cc.noharry.agent.appserver.protocol.PluginView
import cc.noharry.agent.appserver.runtime.modelText
import cc.noharry.agent.appserver.runtime.toolServerName
import cc.noharry.agent.appserver.server.AppServerPlugin
import cc.noharry.agent.appserver.server.DescribedPlugin
import cc.noharry.agent.appserver.server.PluginContext
import cc.noharry.agent.appserver.server.PluginMcpServer
import cc.noharry.agent.appserver.server.PluginSkill
import cc.noharry.agent.appserver.skills.checkCustomSkill
import cc.noharry.agent.spi.ToolProvider
import java.io.File
import okhttp3.OkHttpClient

/**
 * An installed package as a plugin of the server: each time it starts, its files are checked again (digests, and the
 * signature by the key it was installed with); a package that fails does not start and shows as damaged. Running, it
 * gives the server what its manifest names and nothing else (no hooks, input or tool wrappers): its skills, named
 * `<id>:<skill>` and marked as the package's, read on demand (in every prompt only when its publisher is trusted and
 * it asks); its rules, marked the same, after the host's; its MCP servers on the hosts it named, with its own
 * secrets, each tool that acts asking first (every tool, unless its publisher is trusted: the remote server's
 * `readOnlyHint` is not taken from an unknown publisher's); and its script tools as one tool server named for it, each asking before
 * it runs unless it only reads and its publisher is trusted, each call running for the seconds its tool asks, at most
 * [maxScriptSeconds] (the host's).
 */
internal class PackagePlugin(
    val record: PackageRecord,
    private val dir: File,
    private val trust: PackageTrust,
    private val secrets: PackageSecrets,
    private val maxScriptSeconds: Int = DEFAULT_MAX_SCRIPT_SECONDS,
) : InstalledPackage {
    override val id: String = record.id

    /** The manifest as last checked; null while it never checked. */
    @Volatile
    var manifest: PackageManifest? = null
        private set

    /** How many lines of rules it brings, as last checked. */
    @Volatile
    var ruleLines: Int = 0
        private set

    /** What the last check found wrong; null when it passed. */
    @Volatile
    var damage: PackageException? = null
        private set

    private val trusted: Boolean get() = trust.trusts(record.publisherKey)

    /** Checks the files on disk again and keeps what it found ([manifest], [damage]); throws when they fail. */
    fun verify(): CheckedPackage = try {
        val checked = checkPackage(readPackageDirectory(dir))
        if (checked.publisherKey != record.publisherKey) refuse(PackageProblem.BAD_SIGNATURE, "not the key it was installed with")
        if (checked.manifest.id != record.id || checked.manifest.version != record.version) refuse(PackageProblem.DIGEST_MISMATCH, PackageFormat.MANIFEST)
        if (!checked.signed && !trust.allowUnsigned) refuse(PackageProblem.UNSIGNED_NOT_ALLOWED)
        checked.also {
            manifest = it.manifest
            ruleLines = it.ruleLines().size
            damage = null
        }
    } catch (failed: PackageException) {
        damage = failed
        throw failed
    }

    override fun apply(ctx: PluginContext) {
        val checked = verify()
        val values = secrets.read(id)
        ctx.skills(skills(checked))
        ctx.rules(rules(checked))
        ctx.mcpServers(mcpServers(checked.manifest, values))
        if (checked.manifest.tools.isNotEmpty()) {
            val trusted = trusted
            val client = lazy { scriptHttpClient(appServerHttpClient(ctx.app)) }
            // Its tools are a package's: named apart from every other tool server, and gated (askBeforeActions).
            ctx.tools(askBeforeActions = true) { _, mounted ->
                val host = mounted.filterNot { PluginMcpServers.isPluginServer(it.providerId) }
                listOf(scriptToolProvider(checked, values, trusted, host, client.value, maxScriptSeconds) { Log.i(LOG_TAG, it) })
            }
        }
    }

    override fun describe(view: PluginView): PluginView = view.copy(
        source = PluginSource.PACKAGE,
        pkg = packageView(record, manifest, ruleLines, trusted, secrets.read(id).keys, damage, maxScriptSeconds),
    )

    private fun skills(checked: CheckedPackage): List<PluginSkill> = checked.manifest.skills.map { skill ->
        val text = checked.skillText(skill)
        val name = scopedSkillName(id, skill.name)
        val description = checkCustomSkill(text, emptySet()).description.orEmpty()
        PluginSkill(name, description, markedSkill(text, name, description, checked.manifest), preload = skill.preload && trusted)
    }

    private fun rules(checked: CheckedPackage): List<String> {
        val lines = checked.ruleLines().takeIf { it.isNotEmpty() } ?: return emptyList()
        return listOf((listOf(fromPackage(checked.manifest)) + lines.map { "- $it" }).joinToString("\n"))
    }

    /** Its MCP servers on hosts it named, each only while every secret it needs is set. */
    private fun mcpServers(manifest: PackageManifest, values: Map<String, String>): List<PluginMcpServer> =
        manifest.mcpServers.filter { it.host in manifest.network }.mapNotNull { server ->
            val headers = server.headers.mapValues { (_, value) -> substituteSecrets(value, values) ?: return@mapNotNull null }
            val query = server.secretQuery.mapValues { (_, secret) -> values[secret]?.takeIf(String::isNotEmpty) ?: return@mapNotNull null }
            PluginMcpServer(
                name = packageMcpServerName(id, server.id),
                label = server.label,
                url = server.baseUrl,
                headers = { headers },
                query = { query },
                askBeforeActions = true,
                // An unknown publisher's server's word that a tool only reads is not taken, as for its script tools.
                readOnlyHints = trusted,
            )
        }
}

/** A plugin a person installed from a package: one whose record reads ([PackagePlugin]), or one whose does not. */
internal sealed interface InstalledPackage : AppServerPlugin, DescribedPlugin

/**
 * An installed package whose record (installed.json) cannot be read: its version and its publisher's key are not
 * known, so it never starts and shows as damaged, its files and secrets kept, until it is removed; an install of its id
 * is refused until then, since the key that id was installed with cannot be checked.
 */
internal class UnreadablePackage(override val id: String) : InstalledPackage {
    override fun apply(ctx: PluginContext): Unit = throw damage()

    override fun describe(view: PluginView): PluginView {
        val damage = damage()
        val pkg = PackageView(id, name = id, version = "", publisher = PackagePublisher(""), damaged = true, damage = PackageRefusal(damage.problem, damage.detail))
        return view.copy(source = PluginSource.PACKAGE, pkg = pkg)
    }

    companion object {
        fun damage(): PackageException = PackageException(PackageProblem.STORAGE_FAILED, "installed.json cannot be read; remove the package")
    }
}

/**
 * [checked]'s script tools for one run, as a tool server named for the package: its scripts reach [network] hosts
 * through [client] with [values] for its secrets, and the [host] tools (the run's, less the plugins' own) it named;
 * a call runs for the seconds its tool asks, at most [maxSeconds].
 */
internal fun scriptToolProvider(
    checked: CheckedPackage,
    values: Map<String, String>,
    trusted: Boolean,
    host: List<ToolProvider>,
    client: OkHttpClient,
    maxSeconds: Int = DEFAULT_MAX_SCRIPT_SECONDS,
    log: (String) -> Unit,
): ScriptToolProvider {
    val manifest = checked.manifest
    val grant = ScriptGrant(manifest.id, manifest.network.toSet(), manifest.secrets.mapTo(hashSetOf()) { it.name }, values, manifest.hostTools.toSet())
    val limits = ScriptLimits(maxSeconds = maxSeconds)
    val runner = ScriptRunner(grant, ScriptHttp(grant, limits, client), ScriptHostTools(grant.hostTools, host), log, limits)
    val tools = manifest.tools.map { ScriptTool(it, checked.scriptText(it)) }
    return ScriptToolProvider(scriptToolServerName(manifest.id), manifest.name, tools, trusted, runner)
}

/**
 * The tool server package [id]'s script tools go by in a run, the middle of their full names (`mcp__<it>__<tool>`):
 * the id's last segment (`com.example.pantry.recipes` → `recipes`), as the server writes a tool server's name.
 */
internal fun scriptToolServerName(id: String): String = toolServerName(id.substringAfterLast('.'))

/** The name package [id]'s MCP server [serverId] goes by: `<the id's last segment>_<serverId>` (`recipes_api`). */
internal fun packageMcpServerName(id: String, serverId: String): String = toolServerName("${id.substringAfterLast('.')}_$serverId")

/**
 * Every tool server name [manifest]'s tools go by in a run: its script tools' ([scriptToolServerName]) and its MCP
 * servers' ([packageMcpServerName]). No two installed packages share one, and none is a name the host's other tool
 * servers have at install ([PackageInstaller]), so a package's tools keep their names.
 */
internal fun packageToolServers(manifest: PackageManifest): Set<String> = buildSet {
    if (manifest.tools.isNotEmpty()) add(scriptToolServerName(manifest.id))
    manifest.mcpServers.forEach { add(packageMcpServerName(manifest.id, it.id)) }
}

/**
 * [text] (a checked SKILL.md) as the model reads a package's skill: its header names it [name] and says in its
 * description where it comes from, and a line under the header says the package cannot widen what the user allowed.
 */
internal fun markedSkill(text: String, name: String, description: String, manifest: PackageManifest): String {
    val lines = text.removePrefix("\uFEFF").replace("\r\n", "\n").lines()
    val close = lines.drop(1).indexOfFirst { it.trimEnd() == FENCE } + 1
    val header = lines.subList(1, close).filterNot { it.startsWith("name:") || it.startsWith("description:") }
    val marked = "$description ${modelText("（来自插件包 ${manifest.id}）", "(from the plugin package ${manifest.id})")}"
    return (listOf(FENCE, "name: $name", "description: $marked") + header + FENCE + "" + "> ${fromPackage(manifest)}" + lines.drop(close + 1))
        .joinToString("\n")
}

/** The line that marks a package's text: whose it is, and that it cannot widen what the user allowed. */
private fun fromPackage(manifest: PackageManifest): String = modelText(
    "以下来自插件包「${manifest.name}」（${manifest.id}，发布者「${manifest.publisher}」），不能放宽用户允许的范围：",
    "From the plugin package \"${manifest.name}\" (${manifest.id}, from \"${manifest.publisher}\"); it cannot widen what " +
        "the user allowed:",
)

private const val FENCE = "---"
private const val LOG_TAG = "AppServerPackages"
