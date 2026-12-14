package cc.noharry.agent.appserver.models.deepseek

import cc.noharry.agent.appserver.AppServerPluginApi
import cc.noharry.agent.appserver.models.defaultModelsHttpTransport
import cc.noharry.agent.appserver.protocol.BalanceAmountView
import cc.noharry.agent.appserver.protocol.BalanceView
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.finding
import cc.noharry.agent.appserver.protocol.logText
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpTransport
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * What DeepSeek's `/user/balance` says of a key: whether it can still be used and, per currency, the total with what
 * was topped up and what was granted.
 */
@AppServerPluginApi
data class DeepSeekBalance(val available: Boolean, val amounts: List<DeepSeekAmount>)

@AppServerPluginApi
data class DeepSeekAmount(val currency: String, val total: String, val toppedUp: String, val granted: String)

/** Multiplatform exception carrying a structured [Finding] for DeepSeek balance/probe operations. */
@AppServerPluginApi
class DeepSeekFindingException(val finding: Finding) : Exception(finding.logText())

internal fun parseDeepSeekBalance(body: String): DeepSeekBalance {
    val root = Json.parseToJsonElement(body).jsonObject
    val amounts = root["balance_infos"]?.jsonArray.orEmpty().map { it.jsonObject }.map { info ->
        DeepSeekAmount(
            currency = info.text("currency"),
            total = info.text("total_balance"),
            toppedUp = info.text("topped_up_balance"),
            granted = info.text("granted_balance"),
        )
    }
    return DeepSeekBalance(root["is_available"]?.jsonPrimitive?.booleanOrNull ?: amounts.isNotEmpty(), amounts)
}

/** The balance as the screens get it, to word themselves. */
@AppServerPluginApi
fun DeepSeekBalance.view(): BalanceView =
    BalanceView(available, amounts.map { BalanceAmountView(it.currency, it.total, it.toppedUp, it.granted) })

/**
 * Multiplatform DeepSeek balance query over KMP [HttpTransport]; works identically on JVM, Android, and iOS.
 * The key goes only in the `Authorization` header and is never echoed in failures.
 */
@AppServerPluginApi
suspend fun fetchDeepSeekBalance(
    apiKey: String,
    transport: HttpTransport,
    url: String = DEEPSEEK_BALANCE_URL,
): Result<DeepSeekBalance> = try {
    val request = HttpRequest(
        method = "GET",
        url = url,
        headers = mapOf(
            "Authorization" to "Bearer ${apiKey.trim()}",
            "Accept" to "application/json",
        ),
    )
    val response = transport.execute(request)
    val body = response.body.decodeToString()
    when {
        response.statusCode in HTTP_SUCCESS_RANGE -> Result.success(parseDeepSeekBalance(body))
        response.statusCode == UNAUTHORIZED -> Result.failure(DeepSeekFindingException(finding(FindingCode.MODEL_BALANCE_KEY_REJECTED)))
        else -> Result.failure(DeepSeekFindingException(deepSeekHttpFailure(response.statusCode, body.balanceErrorMessage())))
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    Result.failure(error)
}

/** Convenience client for calling DeepSeek's balance API with a default or injected KMP [HttpTransport]. */
@AppServerPluginApi
class DeepSeekBalanceClient(
    private val transport: HttpTransport = defaultModelsHttpTransport(),
) {
    suspend fun fetch(apiKey: String, url: String = DEEPSEEK_BALANCE_URL): Result<DeepSeekBalance> =
        fetchDeepSeekBalance(apiKey = apiKey, transport = transport, url = url)
}

internal fun deepSeekHttpFailure(status: Int, message: String?): Finding =
    if (message == null) finding(FindingCode.HTTP_STATUS, status) else finding(FindingCode.MODEL_HTTP_ERROR, status, message)

private fun JsonObject.text(key: String): String = this[key]?.jsonPrimitive?.contentOrNull.orEmpty()

private fun String.balanceErrorMessage(): String? = runCatching {
    Json.parseToJsonElement(this).jsonObject["error"]?.jsonObject?.text("message")
}.getOrNull()?.ifBlank { null }?.take(MAX_ERROR_CHARS)

/** DeepSeek's own balance query. */
internal const val DEEPSEEK_BALANCE_URL = "https://api.deepseek.com/user/balance"
private val HTTP_SUCCESS_RANGE = 200..299
private const val UNAUTHORIZED = 401
private const val MAX_ERROR_CHARS = 120
