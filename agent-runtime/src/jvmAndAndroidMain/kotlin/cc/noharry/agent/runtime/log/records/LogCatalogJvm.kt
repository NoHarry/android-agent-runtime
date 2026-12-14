package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.runtime.log.LogCodec
import cc.noharry.agent.runtime.log.store.LogSchema
import java.util.concurrent.Callable

/**
 * Full JVM/Android catalogue rendering delegating to the pure-Kotlin [LogCatalog.render] core in `commonMain`.
 */
internal fun LogCatalog.text(): String = render(
    formatVersion = LogCodec.FORMAT_VERSION,
    codecs = RecordCodecs.all,
    canonicalRequest = CanonicalRequest,
    schemaLines = LogSchema.catalogue(),
)

/** The catalogue's text for the build's `logCatalogCheck` and `logCatalogDump`, which load this class by name. */
internal class LogCatalogText : Callable<String> {
    override fun call(): String = LogCatalog.text()
}
