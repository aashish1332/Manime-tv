package me.desidubanime.tv.player

import me.desidubanime.tv.data.model.HubLink

/**
 * Server-list order within one source: higher resolution first, then larger
 * file size, then an "HQ" label. Source pages list "1080P x265 10bit" before
 * "1080P x264 HQ", even when the HQ file is much larger, so the page order
 * alone is not a quality order.
 */
object QualityOrder {
    private val resolutionRx = Regex("""(\d{3,4})[Pp]\b""")
    private val sizeRx = Regex("""(\d+(?:\.\d+)?)\s*(KB|MB|GB|TB)\b""", RegexOption.IGNORE_CASE)
    private val hqRx = Regex("""\bHQ\b""", RegexOption.IGNORE_CASE)

    fun resolution(label: String): Int =
        resolutionRx.find(label)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    fun isHq(label: String): Boolean = hqRx.containsMatchIn(label)

    fun sizeBytes(label: String): Long {
        val m = sizeRx.find(label) ?: return 0L
        val amount = m.groupValues[1].toDoubleOrNull() ?: return 0L
        val unit = when (m.groupValues[2].uppercase()) {
            "KB" -> 1024.0
            "MB" -> 1024.0 * 1024.0
            "GB" -> 1024.0 * 1024.0 * 1024.0
            else -> 1024.0 * 1024.0 * 1024.0 * 1024.0
        }
        return (amount * unit).toLong()
    }

    /** Higher resolution, larger file, then HQ. Ties keep the original order. */
    val labelOrder: Comparator<String> = compareByDescending<String> { resolution(it) }
        .thenByDescending { sizeBytes(it) }
        .thenByDescending { isHq(it) }

    val linkOrder: Comparator<HubLink> = Comparator { a, b ->
        labelOrder.compare(a.quality, b.quality)
    }
}
