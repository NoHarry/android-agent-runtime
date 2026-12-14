package cc.noharry.agent.appserver.models

import cc.noharry.agent.appserver.AppServerPluginApi
import cc.noharry.agent.appserver.protocol.CalendarDate
import cc.noharry.agent.appserver.protocol.ServiceView
import cc.noharry.agent.appserver.protocol.UtcOffset
import cc.noharry.agent.platform.PlatformClock

/**
 * Multiplatform model service catalog compiled directly from the single-source-of-truth `services.json`.
 * Identical across JVM, Android, iOS Arm64, and iOS Simulator Arm64 without runtime classpath/bundle lookups.
 */
@AppServerPluginApi
object CoreServiceCatalog {
    /** Classpath resource path of the canonical `services.json` file. */
    const val RESOURCE: String = "cc/noharry/agent/appserver/models/services.json"

    /** Raw JSON content of `services.json` embedded at build time. */
    val embeddedJson: String get() = EmbeddedServicesCatalog.json

    internal val data: CatalogData by lazy { decodeCatalogData(EmbeddedServicesCatalog.json) }

    /** Catalog format version declared in `services.json`. */
    val format: Int get() = data.format

    /** Every known model service, in `services.json` order. */
    val services: List<ModelServiceDescriptor> by lazy { read(data) }

    /** Looks up a service by [id], throwing when absent. */
    fun service(id: String): ModelServiceDescriptor =
        serviceOrNull(id) ?: error("No model service $id in $RESOURCE.")

    /** Looks up a service by [id], or null when absent. */
    fun serviceOrNull(id: String): ModelServiceDescriptor? =
        services.firstOrNull { it.id == id }

    /** First service whose hosts cover [baseUrl], or null when unknown. */
    fun serviceAt(baseUrl: String): ModelServiceDescriptor? =
        services.firstOrNull { it.serves(baseUrl) }

    /** Parses an arbitrary `services.json` document into [ModelServiceDescriptor] entries. */
    fun parseJson(json: String): List<ModelServiceDescriptor> = read(decodeCatalogData(json))

    /** Protocol views for all catalog services in order. */
    fun serviceViews(): List<ServiceView> = services.map { it.view() }

    /** Current UTC calendar date via [PlatformClock]. */
    fun currentUtcDate(): CalendarDate =
        CalendarDate.fromEpochMillis(PlatformClock.currentTimeMillis(), UtcOffset.UTC)

    internal fun read(data: CatalogData): List<ModelServiceDescriptor> =
        data.services.map { it.toCoreService() }
}
