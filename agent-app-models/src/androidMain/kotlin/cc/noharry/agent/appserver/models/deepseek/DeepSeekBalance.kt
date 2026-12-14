package cc.noharry.agent.appserver.models.deepseek

import cc.noharry.agent.appserver.FoundException
import cc.noharry.agent.appserver.models.okHttpClientTransport
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/**
 * Asks DeepSeek with [apiKey] (or the relay at [url]); the key goes only there, in the header, never into a log. A
 * failure the server can name is a [FoundException].
 */
@cc.noharry.agent.appserver.AppServerPluginApi
suspend fun fetchDeepSeekBalance(
    apiKey: String,
    client: OkHttpClient = BALANCE_CLIENT,
    url: String = DEEPSEEK_BALANCE_URL,
): Result<DeepSeekBalance> = withContext(Dispatchers.IO) {
    fetchDeepSeekBalance(apiKey = apiKey, transport = okHttpClientTransport(client), url = url).recoverCatching { error ->
        if (error is DeepSeekFindingException) throw FoundException(error.finding)
        throw error
    }
}

private val BALANCE_CLIENT = OkHttpClient.Builder()
    .connectTimeout(8, TimeUnit.SECONDS)
    .readTimeout(10, TimeUnit.SECONDS)
    .callTimeout(15, TimeUnit.SECONDS)
    .build()
