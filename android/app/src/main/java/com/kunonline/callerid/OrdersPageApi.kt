package com.kunonline.callerid

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate

/** One server-side page of orders plus the authoritative totals for the active filter. */
data class OrdersPageResult(
    val ok: Boolean,
    val message: String,
    val orders: List<OrderUi> = emptyList(),
    val total: Int = 0,
    val counts: Map<String, Int> = emptyMap(),
    val unsupported: Boolean = false
)

/** Pure mapping from the app's local date period to the page endpoint's from/to values.
 *  "All time" must not send a range at all, otherwise the server would narrow the set. */
internal fun ordersPageRange(from: LocalDate, to: LocalDate): Pair<String, String> {
    val earliest = LocalDate.of(1900, 1, 1)
    val latest = LocalDate.of(2999, 12, 31)
    return (if (from.isBefore(earliest)) "" else from.toString()) to
        (if (to.isAfter(latest)) "" else to.toString())
}

/** Chip totals come from the server's per-state counts, so they stay correct even
 *  while only the first pages are loaded on the device. */
internal fun ordersPageTabCounts(counts: Map<String, Int>, states: Set<String>): Int =
    if (states.isEmpty()) counts.values.sum() else counts.filterKeys { it in states }.values.sum()

/**
 * GET /api/orders/page — one small page instead of the whole /api/state snapshot.
 * Filtering, sorting and counting happen in SQL on the server. Read-only: it never
 * writes order data, and every request is still authorised server-side.
 */
object KunOrdersPageApi {
    private const val BASE_URL = "https://app.kun-online.com"
    const val PAGE_SIZE = 40

    fun fetch(
        context: Context,
        offset: Int = 0,
        limit: Int = PAGE_SIZE,
        query: String = "",
        from: String = "",
        to: String = "",
        tab: String = "all"
    ): OrdersPageResult {
        val cookie = KunApi.sessionCookie(context) ?: return OrdersPageResult(false, "سجّل الدخول أولاً")
        val scope = KunApi.resolveScope(cookie, context)
        val params = buildList {
            if (scope.clientId.isNotBlank()) add("clientId=" + enc(scope.clientId))
            if (scope.storeId.isNotBlank()) add("storeId=" + enc(scope.storeId))
            add("limit=" + limit.coerceIn(5, 200))
            add("offset=" + offset.coerceAtLeast(0))
            add("tab=" + enc(tab.ifBlank { "all" }))
            add("sort=age")
            add("dir=desc")
            if (query.isNotBlank()) add("q=" + enc(query))
            if (from.isNotBlank()) add("from=" + enc(from))
            if (to.isNotBlank()) add("to=" + enc(to))
        }.joinToString("&")
        return try {
            val connection = (URL(BASE_URL + "/api/orders/page?" + params).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 10_000
                readTimeout = 20_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Cookie", cookie)
                setRequestProperty("X-Kun-Mobile", "native-android/" + BuildConfig.VERSION_NAME)
            }
            try {
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code == 401) KunApi.onUnauthorized(context, cookie)
                if (KunApi.sessionCookie(context) != cookie) {
                    return OrdersPageResult(false, "تغيّرت جلسة الحساب")
                }
                readPage(code, text)
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            OrdersPageResult(false, "تعذر الاتصال بكن أونلاين")
        }
    }

    /** Parsing and fallback decisions stay pure so they are covered by unit tests. */
    internal fun readPage(code: Int, text: String): OrdersPageResult {
        if (code == 404 || code == 405) {
            return OrdersPageResult(false, "السيرفر لا يدعم صفحة الطلبات بعد", unsupported = true)
        }
        if (code == 401 || code == 403) {
            return OrdersPageResult(false, "انتهت الجلسة — سجّل الدخول من جديد")
        }
        if (code !in 200..299) {
            val message = runCatching { JSONObject(text).optString("error") }.getOrDefault("")
            return OrdersPageResult(false, message.ifBlank { "تعذر تحميل صفحة الطلبات" })
        }
        val root = runCatching { JSONObject(text) }.getOrNull()
            ?: return OrdersPageResult(false, "رد صفحة الطلبات غير صالح")
        val rows = root.optJSONArray("rows")
            ?: return OrdersPageResult(false, "رد صفحة الطلبات لا يحتوي صفوف")
        val countsObject = root.optJSONObject("counts")
        val counts = buildMap {
            if (countsObject != null) {
                val keys = countsObject.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    put(key, countsObject.optInt(key))
                }
            }
        }
        return OrdersPageResult(true, "", CommerceParser.parseOrderRows(rows), root.optInt("total"), counts)
    }

    private fun enc(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())
}
