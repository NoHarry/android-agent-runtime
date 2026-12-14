@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.models.deepseek

import android.content.Context
import cc.noharry.agent.appserver.model.ProviderConfig
import cc.noharry.agent.appserver.model.ProviderProfile
import cc.noharry.agent.appserver.model.WebLookup
import cc.noharry.agent.appserver.models.okHttpClientTransport
import cc.noharry.agent.runtime.WebFallbackPage
import cc.noharry.agent.runtime.WebSearchResult
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/**
 * Android [WebLookup] wrapper over the multiplatform [DeepSeekToolsClient] backed by an [OkHttpClient].
 */
internal class DeepSeekWebSearch(
    private val apiKey: () -> String,
    private val baseUrl: String = DEEPSEEK_TOOLS_URL,
    private val client: OkHttpClient = SEARCH_CLIENT,
) : WebLookup {
    private val tools = DeepSeekToolsClient(apiKey = apiKey, baseUrl = baseUrl, transport = okHttpClientTransport(client))

    /** DeepSeek's host, or the relay's a check found the APIs behind ([DeepSeekProbes]). */
    override val label: String = tools.label

    override suspend fun search(query: String, count: Int): List<WebSearchResult> = try {
        tools.search(query, count).map { hit ->
            WebSearchResult(title = hit.title, url = hit.url, summary = hit.summary, site = hit.site, date = hit.date)
        }
    } catch (error: DeepSeekToolsException) {
        throw IOException(error.message, error)
    }

    override suspend fun fetch(url: String): WebFallbackPage? =
        tools.fetch(url)?.let { page -> WebFallbackPage(page.title, page.markdown) }
}

/**
 * DeepSeek's Search and Fetch APIs with [profile]'s key: on DeepSeek's own host, or behind a relay where the check
 * ([DeepSeekProbes]) found them for the base URL and key the profile has now; null otherwise.
 */
internal fun ProviderConfig.deepSeekToolsOf(context: Context, profile: ProviderProfile): DeepSeekWebSearch? {
    val url = deepSeekToolsUrl(context, profile) ?: return null
    if (profile.isDeepSeek()) return DeepSeekWebSearch(apiKey = { effectiveApiKey(profile) })
    return DeepSeekWebSearch(apiKey = { effectiveApiKey(profile) }, baseUrl = url, client = deepSeekRelayClient(context))
}

internal fun ProviderConfig.deepSeekToolsUrl(context: Context, profile: ProviderProfile): String? {
    val key = effectiveApiKey(profile).ifBlank { return null }
    return if (profile.isDeepSeek()) DEEPSEEK_TOOLS_URL else DeepSeekProbes.current(context, profile, key)?.tools?.url
}

/** Whether [this] profile is on DeepSeek's own host. */
@cc.noharry.agent.appserver.AppServerPluginApi
fun ProviderProfile.isDeepSeek(): Boolean = baseUrl.isDeepSeekUrl()

private val SEARCH_CLIENT = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .callTimeout(40, TimeUnit.SECONDS)
    .build()
