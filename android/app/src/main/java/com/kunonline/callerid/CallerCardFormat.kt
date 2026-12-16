package com.kunonline.callerid

import java.util.Locale

/** Readable order reference for the call card.
 *  Provider prefixes are stripped and long internal ids keep only the tail staff can quote.
 *  Returns an empty string when nothing meaningful is left, so the card hides the row. */
internal fun callerDisplayRef(orderRef: String?): String {
    val raw = orderRef?.trim().orEmpty()
    if (raw.isBlank()) return ""
    val cleaned = raw
        .removePrefix("easyorders:")
        .removePrefix("sheet:easyorders:")
        .trim()
    if (cleaned.isBlank()) return ""
    return if (cleaned.length > 16) "#" + cleaned.takeLast(6) else cleaned
}

/** One amount as Latin digits with thousands separators.
 *  Whole pounds stay whole: 600.0 reads "600", never "600.0". */
internal fun callerPriceNumber(total: Double): String {
    val whole = total.toLong()
    return if (total - whole >= 0.005)
        String.format(Locale.US, "%,.2f", total).trimEnd('0').trimEnd('.')
    else String.format(Locale.US, "%,d", whole)
}

/** Total in Egyptian pounds, or a dash when the payload has no price.
 *  Latin digits with thousands separators so the amount reads at a glance. */
internal fun callerPriceText(total: Double?): String {
    if (total == null || total <= 0.0) return "—"
    return callerPriceNumber(total) + " ج.م"
}

/** Previous-order count as a short sentence; a first-time caller says so. */
internal fun callerPreviousOrdersText(previous: Int): String = when {
    previous <= 0 -> "أول طلب للعميل"
    previous == 1 -> "طلب سابق واحد"
    previous == 2 -> "طلبان سابقان"
    previous <= 10 -> "$previous طلبات سابقة"
    else -> "$previous طلب سابق"
}

/** One compact address line: no repeated governorate and no repeated segments,
 *  which provider imports produce ("أسيوط - أسيوط - ..."). */
internal fun callerCompactAddress(government: String?, address: String?): String {
    val gov = government?.trim().orEmpty()
    val raw = address?.trim().orEmpty()
    val segments = buildList {
        if (raw.isNotBlank()) {
            raw.split("،", " - ", "-", ",").forEach { part ->
                val value = part.trim().trim(',', '.', '،')
                if (value.isNotBlank() && none { it == value }) add(value)
            }
        }
        if (gov.isNotBlank() && none { it == gov || it.contains(gov) }) add(0, gov)
    }
    return segments.joinToString(" - ")
}
