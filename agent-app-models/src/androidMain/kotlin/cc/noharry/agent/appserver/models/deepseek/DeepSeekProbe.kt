package cc.noharry.agent.appserver.models.deepseek

import android.content.Context
import cc.noharry.agent.appserver.FoundException
import cc.noharry.agent.appserver.http.appServerHttpClient
import cc.noharry.agent.appserver.model.ConnectionKey
import cc.noharry.agent.appserver.model.ProviderProfile
import cc.noharry.agent.appserver.models.okHttpClientTransport
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** One check per profile id, beside the profile settings rather than in them. */
@cc.noharry.agent.appserver.AppServerPluginApi
object DeepSeekProbes {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun saved(context: Context, profileId: String): DeepSeekProbe? =
        prefs(context).getString(profileId, null)?.let { runCatching { decodeDeepSeekProbe(it) }.getOrNull() }

    /** [profile]'s check, only if it was made for the endpoint, base URL, model and [apiKey] the profile has now. */
    fun current(context: Context, profile: ProviderProfile, apiKey: String): DeepSeekProbe? =
        saved(context, profile.id)?.takeIf {
            it.fingerprint == deepSeekProbeFingerprint(profile.endpoint, profile.baseUrl, apiKey, profile.model)
        }

    /** Checks [profile] at its base URL with [apiKey], the host's own (the profile's key from its configuration), and keeps the result. */
    suspend fun check(context: Context, profile: ProviderProfile, apiKey: String): DeepSeekProbe =
        check(context, profile, ConnectionKey.typed(apiKey))

    /** Checks [profile] with [apiKey], sent only where it may go ([ConnectionKey.sendTo]), and keeps the result. */
    suspend fun check(context: Context, profile: ProviderProfile, apiKey: ConnectionKey): DeepSeekProbe = withContext(Dispatchers.IO) {
        probeDeepSeek(profile.endpoint, profile.baseUrl, apiKey, profile.model, deepSeekProbeClient(context))
            .also { save(context, profile.id, it) }
    }

    fun save(context: Context, profileId: String, probe: DeepSeekProbe) {
        prefs(context).edit().putString(profileId, encodeDeepSeekProbe(probe)).apply()
    }

    /** Runs [block] on this object's own scope, for callers without one (the adb receiver). */
    fun launch(block: suspend () -> Unit) {
        scope.launch { block() }
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PROBE_PREFS, Context.MODE_PRIVATE)
}

internal suspend fun probeDeepSeek(
    endpoint: ProviderEndpoint,
    baseUrl: String,
    key: ConnectionKey,
    model: String,
    client: OkHttpClient,
): DeepSeekProbe = withContext(Dispatchers.IO) {
    probeDeepSeekWithGuard(
        endpoint = endpoint,
        baseUrl = baseUrl,
        model = model,
        transport = okHttpClientTransport(client),
        fingerprint = deepSeekProbeFingerprint(endpoint, baseUrl, key, model),
        keyGuard = { url ->
            try {
                key.sendTo(url)
            } catch (refused: FoundException) {
                throw DeepSeekFindingException(refused.finding)
            }
        },
    )
}

internal fun deepSeekProbeFingerprint(
    endpoint: ProviderEndpoint,
    baseUrl: String,
    apiKey: ConnectionKey,
    model: String,
): String = apiKey.fingerprint(endpoint.wireName, baseUrl.trim().trimEnd('/'), model.trim())

/** The trust some devices need for some relays (the host's extra roots), with timeouts for a search. */
internal fun deepSeekRelayClient(context: Context): OkHttpClient =
    appServerHttpClient(context).connectTimeout(10, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).callTimeout(40, TimeUnit.SECONDS).build()

private fun deepSeekProbeClient(context: Context): OkHttpClient =
    appServerHttpClient(context).connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS).build()

private const val PROBE_PREFS = "app_server_deepseek_probe"
