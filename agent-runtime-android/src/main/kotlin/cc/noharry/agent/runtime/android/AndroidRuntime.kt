package cc.noharry.agent.runtime.android

import java.io.File

/**
 * [name] under an app directory, as its canonical path. An app's directories sit under `/data/user/0`, a link to
 * `/data/data`, and the storage root is named by the path it resolves to.
 */
internal fun appStorage(dir: File, name: String): File = File(dir, name).let { runCatching { it.canonicalFile }.getOrDefault(it.absoluteFile) }
