package com.kunonline.callerid

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class MobileSummaryRecent(
    val id: String,
    val reference: String,
    val name: String,
    val state: String,
    val total: Double,
    val date: String
)

/** Small server-side aggregate for the home screen: counts, money, rates and the
 *  latest orders for the selected period. Replaces the full state download there. */
data class MobileSummary(
    val ok: Boolean,
    val message: String = "",
    val total: Int = 0,
    val counts: Map<String, Int> = emptyMap(),
    val revenueAll: Double = 0.0,
    val revenueCollected: Double = 0.0,
    val averageOrderValue: Double = 0.0,
    val confirmationRate: Double = 0.0,
    val deliveryRate: Double = 0.0,
    val recent: List<MobileSummaryRecent> = emptyList(),
    val unsupported: Boolean = false
) {
    fun count(vararg states: String): Int = states.sumOf { counts[it] ?: 0 }
}

/**
 * GET /api/mobile/summary — one ~2.5 KB response instead of the ~1.1 MB state
 * snapshot. Read-only, authorised per tenant/store on the server.
 */
object KunMobileSummaryApi {
    private const val BASE_URL = "https://app.kun-online.com"

    fun fetch(context: Context, from: String = "", to: String = "", limit: Int = 8): MobileSummary {
        val cookie = KunApi.sessionCookie(context) ?: return MobileSummary(false, "سجّل الدخول أولاً")
        val scope = KunApi.resolveScope(cookie, context)
        val params = buildList {
            if (scope.clientId.isNotBlank()) add("clientId=" + enc(scope.clientId))
            if (scope.storeId.isNotBlank()) add("storeId=" + enc(scope.storeId))
            if (from.isNotBlank()) add("from=" + enc(from))
            if (to.isNotBlank()) add("to=" + enc(to))
            add("limit=" + limit.coerceIn(1, 20))
        }.joinToString("&")
        return try {
            val connection = (URL(BASE_URL + "/api/mobile/summary?" + params).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 8_000
                readTimeout = 12_000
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
                    return MobileSummary(false, "تغيّرت جلسة الحساب")
                }
                readSummary(code, text)
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            MobileSummary(false, "تعذر الاتصال بكن أونلاين")
        }
    }

    internal fun readSummary(code: Int, text: String): MobileSummary {
        if (code == 404 || code == 405) {
            return MobileSummary(false, "السيرفر لا يدعم ملخص الرئيسية بعد", unsupported = true)
        }
        if (code == 401 || code == 403) {
            return MobileSummary(false, "انتهت الجلسة — سجّل الدخول من جديد")
        }
        if (code !in 200..299) {
            val message = runCatching { JSONObject(text).optString("error") }.getOrDefault("")
            return MobileSummary(false, message.ifBlank { "تعذر تحميل ملخص الرئيسية" })
        }
        val root = runCatching { JSONObject(text) }.getOrNull()
            ?: return MobileSummary(false, "رد ملخص الرئيسية غير صالح")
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
        val revenue = root.optJSONObject("revenue")
        val rates = root.optJSONObject("rates")
        val recentArray = root.optJSONArray("recent")
        val recent = buildList {
            if (recentArray != null) for (index in 0 until recentArray.length()) {
                val row = recentArray.optJSONObject(index) ?: continue
                val id = row.optString("id")
                if (id.isBlank()) continue
                add(
                    MobileSummaryRecent(
                        id = id,
                        reference = row.optString("ref").takeUnless { it.isBlank() || it == "null" }.orEmpty(),
                        name = row.optString("name").takeUnless { it == "null" }.orEmpty(),
                        state = row.optString("state").takeUnless { it == "null" }.orEmpty(),
                        total = row.optDouble("total", 0.0),
                        date = row.optString("date").takeUnless { it == "null" }.orEmpty()
                    )
                )
            }
        }
        return MobileSummary(
            ok = true,
            total = root.optInt("total"),
            counts = counts,
            revenueAll = revenue?.optDouble("all", 0.0) ?: 0.0,
            revenueCollected = revenue?.optDouble("collected", 0.0) ?: 0.0,
            averageOrderValue = root.optDouble("avgOrderValue", 0.0),
            confirmationRate = rates?.optDouble("confirmation", 0.0) ?: 0.0,
            deliveryRate = rates?.optDouble("delivery", 0.0) ?: 0.0,
            recent = recent
        )
    }

    private fun enc(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())
}
