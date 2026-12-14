package cc.noharry.agent.appserver.usage
import android.content.Context
import cc.noharry.agent.appserver.model.modelPrice
import cc.noharry.agent.appserver.protocol.DEFAULT_USD_TO_CNY
import cc.noharry.agent.appserver.protocol.USD
import cc.noharry.agent.appserver.protocol.ModelPrice
import cc.noharry.agent.appserver.protocol.PriceBook
import cc.noharry.agent.appserver.protocol.UsageDays
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Usage and cost: P6 supplies each day and model's token totals. Current profiles choose regional service prices;
 * the independent price book keeps manual and synced prices. The book keeps what was typed in and what a sync
 * found at models.dev; the host's and the services' prices are not kept but taken each time the book is read
 * ([withKnownPrices]), so a change to them applies at once. Only prices are stored under `files/model-usage/`;
 * usage belongs to the conversation log and leaves the totals when its conversation is deleted.
 */
@cc.noharry.agent.appserver.AppServerPluginApi
object UsageStore {
    private val io = Executors.newSingleThreadScheduledExecutor { runnable -> Thread(runnable, "model-usage") }
    private val mutableUsage = MutableStateFlow<UsageDays>(emptyMap())
    private val mutablePrices = MutableStateFlow(PriceBook())
    val usage: StateFlow<UsageDays> = mutableUsage
    val prices: StateFlow<PriceBook> = mutablePrices

    @Volatile private var dir: File? = null
    private var loaded = false
    @Volatile private var ranAt: Map<String, String> = emptyMap()
    @Volatile private var app: Context? = null
    @Volatile private var reader: LoggedUsageReader? = null

    fun init(context: Context) {
        val application = context.applicationContext
        reader?.close()
        app = application
        dir = File(application.filesDir, USAGE_DIR)
        io.execute { loaded = false; ensureLoaded() }
        val next = LoggedUsageReader(application) { days -> mutableUsage.value = days }
        reader = next
        next.changed()
    }

    /** Current P6 totals and the independent price book. No ledger file is read or written. */
    suspend fun read(): Pair<UsageDays, PriceBook> = readWithPlaces().let { it.first to it.second }

    internal suspend fun readWithPlaces(): Triple<UsageDays, PriceBook, Map<String, String>> = withContext(Dispatchers.IO) {
        val days = refresh()
        val book = suspendCoroutine { done -> io.execute { ensureLoaded(); done.resume(mutablePrices.value) } }
        ranAt = app?.let { context -> runCatching {
            cc.noharry.agent.appserver.model.ProviderConfig.load(context).profiles.associate { it.model to it.baseUrl }
        }.getOrDefault(emptyMap()) }.orEmpty()
        Triple(days, book, ranAt)
    }

    internal val hasSource: Boolean get() = reader != null
    internal suspend fun refresh(): UsageDays = reader?.refresh() ?: emptyMap()
    /** [threadId]'s usage read again alone, after its run or a model's answer: not every conversation's. */
    internal suspend fun refreshThread(threadId: String): UsageDays = reader?.refreshThread(threadId) ?: emptyMap()
    internal fun changed() { reader?.changed() }
    internal fun deleted(threadId: String) { reader?.deleted(threadId) }
    internal fun sessionUsage(id: String): cc.noharry.agent.appserver.protocol.TokenUsageState =
        reader?.sessionUsage(id) ?: cc.noharry.agent.appserver.protocol.TokenUsageState()

    internal fun resetForTests() {
        reader?.close()
        reader = null
        app = null
        mutableUsage.value = emptyMap()
    }

    /** Sets or, with null, removes the hand-typed price for [model]; removing lets the next sync fill it. */
    internal fun setManualPrice(model: String, price: ModelPrice?) = io.execute {
        ensureLoaded()
        val prices = mutablePrices.value.prices.toMutableMap()
        if (price == null) prices.remove(model) else prices[model] = price.copy(source = "", pricedAs = null, manual = true, region = null, effectiveFrom = null)
        mutablePrices.value = mutablePrices.value.copy(prices = prices)
        savePrices()
    }

    internal fun setUsdToCny(rate: Double) = io.execute {
        ensureLoaded()
        mutablePrices.value = mutablePrices.value.copy(usdToCny = rate)
        savePrices()
    }

    /**
     * Prices every model seen in the ledger plus [extraModels]: one the host or its service prices ([modelPrice]) needs
     * nothing kept, and a price models.dev gave it before is dropped; the rest from models.dev, fetched only for those;
     * hand-typed prices stay. Calls [done] on the store thread with how many were matched, or the failure.
     */
    internal fun syncPrices(extraModels: Collection<String>, done: (Result<Pair<Int, Int>>) -> Unit) = io.execute {
        ensureLoaded()
        val result = runCatching {
            val models = (mutableUsage.value.values.flatMap { it.keys } + extraModels).filter { it != "unknown" }.toSet()
            val (book, matched) = mutablePrices.value.synced(models, { model -> modelPrice(model, ranAt[model]) }) { fetchModelsDev() }
            mutablePrices.value = book.copy(syncedAtEpochMillis = System.currentTimeMillis())
            savePrices()
            matched to models.size
        }
        done(result)
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val root = dir ?: return
        runCatching { File(root, PRICES_FILE).takeIf(File::isFile)?.readText()?.let(::parsePriceBook) }.getOrNull()?.let { mutablePrices.value = it }
    }

    private fun savePrices() = write(PRICES_FILE, priceBookJson(mutablePrices.value))

    private fun write(name: String, text: String) {
        val root = dir ?: return
        runCatching {
            root.mkdirs()
            val temp = File(root, "$name.tmp")
            temp.writeText(text)
            if (!temp.renameTo(File(root, name))) throw IOException("rename failed")
        }
    }

    private fun fetchModelsDev(): JsonObject {
        val request = Request.Builder().url(MODELS_DEV_URL).build()
        return MODELS_DEV_HTTP.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("models.dev HTTP ${response.code}")
            Json.parseToJsonElement(response.body?.string() ?: throw IOException("models.dev returned nothing")).jsonObject
        }
    }
}

/**
 * [this] book after a sync of [models], and how many have a price: a hand-typed one stays; one [known] prices (the host
 * or its service, taken on each read and never kept) loses any price models.dev gave it before; the rest are priced
 * from the models.dev catalog [fetch] gives, asked only when one is left.
 */
internal fun PriceBook.synced(models: Set<String>, known: (String) -> ModelPrice?, fetch: () -> JsonObject): Pair<PriceBook, Int> {
    val kept = prices.toMutableMap()
    val open = models.filter { kept[it]?.manual != true }
    val live = open.filter { known(it) != null }.toSet()
    kept -= live
    val rest = open.filterNot { it in live }
    val catalog = if (rest.isEmpty()) null else fetch()
    val synced = rest.mapNotNull { model -> catalog?.let { matchModelsDevPrice(it, model) }?.let { model to it } }.toMap()
    kept += synced
    return copy(prices = kept) to live.size + synced.size
}

/** The book as kept: what was typed in and what models.dev gave ([UsageStore.syncPrices] keeps nothing else). */
internal fun priceBookJson(book: PriceBook): String = buildJsonObject {
    put("version", PRICE_BOOK_VERSION)
    put("usdToCny", book.usdToCny)
    book.syncedAtEpochMillis?.let { put("syncedAt", it) }
    putJsonObject("prices") {
        book.prices.forEach { (model, price) ->
            putJsonObject(model) {
                put("input", price.input)
                put("output", price.output)
                price.cacheRead?.let { put("cacheRead", it) }
                price.cacheWrite?.let { put("cacheWrite", it) }
                put("source", price.source)
                price.pricedAs?.let { put("pricedAs", it) }
                put("manual", price.manual)
                put("currency", price.currency)
                price.asOf?.let { put("asOf", it) }
            }
        }
    }
}.toString()

/**
 * A kept book. Whether a price was typed in is what its `manual` says; only a book from before that field (none) takes
 * one with no source, or the old 「手填」, as typed. A book of version 1 also kept the host's and the services' prices,
 * not typed and with a blank or service source: one with a blank source is dropped (models.dev always names its
 * provider), and the others are re-read from the host and the services on each read, which win over them.
 */
internal fun parsePriceBook(text: String): PriceBook {
    val root = Json.parseToJsonElement(text).jsonObject
    val version = root["version"]?.jsonPrimitive?.longOrNull ?: 1L
    val prices = root["prices"]?.jsonObject?.mapNotNull { (model, value) ->
        val entry = value.jsonObject
        fun double(name: String) = entry[name]?.jsonPrimitive?.doubleOrNull
        val input = double("input") ?: return@mapNotNull null
        val output = double("output") ?: return@mapNotNull null
        val source = storedSource(entry["source"]?.jsonPrimitive?.content)
        val manual = entry["manual"]?.jsonPrimitive?.booleanOrNull ?: (entry["source"] == null || source.first.isEmpty())
        if (!manual && source.first.isEmpty() && version < PRICE_BOOK_VERSION) return@mapNotNull null
        model to ModelPrice(
            input = input,
            output = output,
            cacheRead = double("cacheRead"),
            cacheWrite = double("cacheWrite"),
            source = source.first,
            pricedAs = entry["pricedAs"]?.jsonPrimitive?.content ?: source.second,
            manual = manual,
            currency = entry["currency"]?.jsonPrimitive?.content ?: USD,
            asOf = entry["asOf"]?.jsonPrimitive?.content,
        )
    }?.toMap().orEmpty()
    return PriceBook(
        prices = prices,
        usdToCny = root["usdToCny"]?.jsonPrimitive?.doubleOrNull ?: DEFAULT_USD_TO_CNY,
        syncedAtEpochMillis = root["syncedAt"]?.jsonPrimitive?.longOrNull,
    )
}

/**
 * A stored source as (provider, priced as): a book written before sources were data kept 「models.dev · <provider>」,
 * 「…（按 <model>）」 when priced at another model, or 「手填」 for one typed in (blank provider).
 */
private fun storedSource(stored: String?): Pair<String, String?> {
    val text = stored.orEmpty()
    val pricedAs = LEGACY_PRICED_AS.matchEntire(text)
    val source = (pricedAs?.groupValues?.get(1) ?: text).removePrefix(LEGACY_SOURCE_PREFIX).takeUnless { it == LEGACY_MANUAL_SOURCE }.orEmpty()
    return source to pricedAs?.groupValues?.get(2)
}

private val LEGACY_PRICED_AS = Regex("(.*)（按 (.+)）")
private const val LEGACY_SOURCE_PREFIX = "models.dev · "
private const val LEGACY_MANUAL_SOURCE = "手填"

/** Not one of the Clear runtime data targets, and nothing in the UI clears it. */
internal const val USAGE_DIR = "model-usage"
private const val PRICES_FILE = "model-prices.json"

/** 2: the book keeps only typed and models.dev prices. */
private const val PRICE_BOOK_VERSION = 2L
private const val MODELS_DEV_URL = "https://models.dev/api.json"
private val MODELS_DEV_HTTP = OkHttpClient.Builder().callTimeout(60, TimeUnit.SECONDS).build()
