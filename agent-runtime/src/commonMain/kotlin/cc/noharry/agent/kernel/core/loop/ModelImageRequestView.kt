package cc.noharry.agent.kernel.core.loop
import cc.noharry.agent.spi.model.ModelMessage

/**
 * Derived per-request view of message images. Canonical history and the EventLog keep every image.
 *
 * A text-only model gets a text placeholder for each image. Otherwise the newest [keepNewest] images
 * stay and older ones fold into text [foldStep] at a time, oldest first. The prompt prefix therefore
 * changes once per step, not on every call, and a folded image never comes back.
 */
internal class ModelImageRequestView(
    internal val imageInputEnabled: Boolean = true,
    internal val keepNewest: Int = DEFAULT_KEEP_NEWEST_IMAGES,
    internal val foldStep: Int = DEFAULT_IMAGE_FOLD_STEP,
) {
    init {
        require(keepNewest >= 0) { "keepNewest must not be negative." }
        require(foldStep > 0) { "foldStep must be positive." }
    }

    /** Returns [messages] with the oldest images replaced by placeholders, or unchanged. */
    fun apply(messages: List<ModelMessage>): List<ModelMessage> {
        val folds = foldedPerMessage(messages.map { it.images.size })
        if (folds.all { it == 0 }) return messages
        return messages.mapIndexed { index, message ->
            val fold = folds[index]
            if (fold == 0) return@mapIndexed message
            message.copy(
                content = message.content + message.images.take(fold).joinToString("") { placeholder(it.sourcePath) },
                images = message.images.drop(fold),
            )
        }
    }

    /** How many images of each message fold into text, for messages holding [counts] images: the oldest first. */
    fun foldedPerMessage(counts: List<Int>): List<Int> {
        var remaining = foldedCount(counts.sum())
        return counts.map { count -> minOf(remaining, count).also { remaining -= it } }
    }

    /** The text an image from [sourcePath] folds into, appended to its message's content. */
    fun placeholder(sourcePath: String): String =
        "\n[image omitted: ${if (imageInputEnabled) FOLDED_IMAGE_REASON else TEXT_ONLY_IMAGE_REASON}: $sourcePath]"

    /** How many of [total] images, oldest first, fold into text. */
    fun foldedCount(total: Int): Int = when {
        !imageInputEnabled -> total
        total <= keepNewest -> 0
        else -> ((total - keepNewest) / foldStep) * foldStep
    }
}

internal const val DEFAULT_KEEP_NEWEST_IMAGES = 6
internal const val DEFAULT_IMAGE_FOLD_STEP = 7
internal const val LEGACY_IMAGE_FOLD_STEP = 3
private const val FOLDED_IMAGE_REASON = "older images fold first, newer ones follow"
private const val TEXT_ONLY_IMAGE_REASON = "this model accepts text only"
