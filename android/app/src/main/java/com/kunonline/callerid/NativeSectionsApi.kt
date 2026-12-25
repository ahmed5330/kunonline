package com.kunonline.callerid

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import java.time.ZoneId

data class NativeSectionResult(
    val ok: Boolean,
    val message: String = "",
    val code: Int = 0,
    val obj: JSONObject? = null,
    val array: JSONArray? = null
)

object NativeSectionsApi {
    private const val BASE_URL = "https://app.kun-online.com"

    fun scope(context: Context): ScopeInfo {
        val cookie = KunApi.sessionCookie(context) ?: return ScopeInfo()
        return runCatching { KunApi.resolveScope(cookie, context) }.getOrDefault(ScopeInfo())
    }

    fun get(context: Context, path: String, scoped: Boolean = false): NativeSectionResult =
        request(context, "GET", if (scoped) scopedPath(context, path) else path)

    fun post(context: Context, path: String, body: JSONObject = JSONObject(), scoped: Boolean = false): NativeSectionResult =
        request(context, "POST", if (scoped) scopedPath(context, path) else path, body)

    fun delete(context: Context, path: String, body: JSONObject = JSONObject(), scoped: Boolean = false): NativeSectionResult =
        request(context, "DELETE", if (scoped) scopedPath(context, path) else path, body)

    fun put(context: Context, path: String, body: JSONObject = JSONObject()): NativeSectionResult =
        request(context, "PUT", path, body)

    fun printing(context: Context): NativeSectionResult = get(context, "/api/printing", scoped = true)

    fun queueJt(context: Context, orderId: String, storeId: String? = null): NativeSectionResult {
        val scope = scope(context)
        if (scope.clientId.isBlank()) return NativeSectionResult(false, "تعذر تحديد حساب العميل")
        val sid = storeId?.takeIf { it.isNotBlank() } ?: scope.storeId.takeIf { it.isNotBlank() }
        val query = buildString {
            append("?clientId=").append(enc(scope.clientId))
            if (!sid.isNullOrBlank()) append("&storeId=").append(enc(sid))
        }
        val body = JSONObject().put("clientId", scope.clientId)
        if (!sid.isNullOrBlank()) body.put("storeId", sid)
        return post(context, "/api/jt/shipments/${enc(orderId)}$query", body)
    }

    fun printJt(context: Context, orderId: String, storeId: String? = null): NativeSectionResult {
        val scope = scope(context)
        if (scope.clientId.isBlank()) return NativeSectionResult(false, "تعذر تحديد حساب العميل")
        val sid = storeId?.takeIf { it.isNotBlank() } ?: scope.storeId.takeIf { it.isNotBlank() }
        val query = buildString {
            append("?clientId=").append(enc(scope.clientId))
            if (!sid.isNullOrBlank()) append("&storeId=").append(enc(sid))
        }
        val body = JSONObject().put("clientId", scope.clientId)
        if (!sid.isNullOrBlank()) body.put("storeId", sid)
        return post(context, "/api/jt/shipments/${enc(orderId)}/print$query", body)
    }

    suspend fun finance(context: Context, fromDate: String = "", toDate: String = ""): Map<String, NativeSectionResult> = coroutineScope {
        val selected = scope(context)
        val today = LocalDate.now(ZoneId.of("Africa/Cairo"))
        val resolvedFrom = fromDate.ifBlank { today.withDayOfMonth(1).toString() }
        val resolvedTo = toDate.ifBlank { today.toString() }
        val dates = "from=${enc(resolvedFrom)}&to=${enc(resolvedTo)}"
        val dashboard = async(Dispatchers.IO) { get(context, scopedPath(selected, "/api/dashboard?$dates")) }
        val overview = async(Dispatchers.IO) { get(context, scopedPath(selected, "/api/accounting/overview?$dates")) }
        val entries = async(Dispatchers.IO) { get(context, scopedPath(selected, "/api/accounting/entries?limit=60&$dates")) }
        val collected = async(Dispatchers.IO) { get(context, scopedPath(selected, "/api/accounting/collected-profit?$dates")) }
        val cod = async(Dispatchers.IO) { get(context, scopedPath(selected, "/api/cod-reconciliation")) }
        linkedMapOf(
            "dashboard" to dashboard.await(),
            "overview" to overview.await(),
            "entries" to entries.await(),
            "collected" to collected.await(),
            "cod" to cod.await()
        )
    }

    fun resolveCodReconciliation(context: Context, id: String, note: String = "تسوية مؤكدة من تطبيق الموبايل"): NativeSectionResult {
        val selected = scope(context)
        if (selected.clientId.isBlank()) return NativeSectionResult(false, "اختر حساب العميل أولًا", 400)
        val body = JSONObject()
            .put("clientId", selected.clientId)
            .put("note", note)
        if (selected.storeId.isNotBlank()) body.put("storeId", selected.storeId)
        return request(context, "PATCH", scopedPath(selected, "/api/cod-reconciliation/${enc(id)}/resolve"), body)
    }

    // Fetch independent accounting resources concurrently, with one verified tenant/store scope.
    // The backend defaults to *today* when from/to are omitted, so always send a range.
    suspend fun accounting(context: Context, fromDate: String, toDate: String): Map<String, NativeSectionResult> = coroutineScope {
        val selected = scope(context)
        if (selected.clientId.isBlank()) {
            val error = NativeSectionResult(false, "اختر حساب العميل والمتجر أولًا", 400)
            return@coroutineScope linkedMapOf("overview" to error, "entries" to error, "catalog" to error)
        }
        val dates = "from=${enc(fromDate)}&to=${enc(toDate)}"
        val overview = async(Dispatchers.IO) {
            get(context, scopedPath(selected, "/api/accounting/overview?$dates"))
        }
        val entries = async(Dispatchers.IO) {
            get(context, scopedPath(selected, "/api/accounting/entries?limit=150&$dates"))
        }
        val catalog = async(Dispatchers.IO) {
            get(context, "/api/accounting/catalog")
        }
        linkedMapOf(
            "overview" to overview.await(),
            "entries" to entries.await(),
            "catalog" to catalog.await()
        )
    }

    fun addAccountingEntry(context: Context, payload: JSONObject): NativeSectionResult {
        val selected = scope(context)
        if (selected.clientId.isBlank()) return NativeSectionResult(false, "اختر حساب العميل أولًا", 400)
        // Non-owner employee sessions need an explicit clientId in POST requests.
        val scopedPayload = JSONObject(payload.toString()).put("clientId", selected.clientId)
        return post(context, "/api/accounting/entries", scopedPayload)
    }

    fun deleteAccountingEntry(context: Context, id: String, storeId: String): NativeSectionResult {
        val selected = scope(context)
        if (selected.clientId.isBlank()) return NativeSectionResult(false, "اختر حساب العميل أولًا", 400)
        return delete(
            context,
            "/api/accounting/entries/${enc(id)}",
            JSONObject().put("storeId", storeId).put("clientId", selected.clientId)
        )
    }

    suspend fun inventory(context: Context): Map<String, NativeSectionResult> = coroutineScope {
        val selected = scope(context)
        val products = async(Dispatchers.IO) { get(context, scopedPath(selected, "/api/catalog/products")) }
        val log = async(Dispatchers.IO) { get(context, scopedPath(selected, "/api/inventory/stock-log?limit=200")) }
        val suppliers = async(Dispatchers.IO) { get(context, scopedPath(selected, "/api/suppliers")) }
        val tracking = async(Dispatchers.IO) { get(context, scopedPath(selected, "/api/inventory/unit-tracking/summary")) }
        linkedMapOf(
            "products" to products.await(),
            "log" to log.await(),
            "suppliers" to suppliers.await(),
            "tracking" to tracking.await()
        )
    }

    fun lookupInventoryUnit(context: Context, code: String): NativeSectionResult =
        get(context, "/api/inventory/unit-tracking/lookup?code=${enc(code)}", scoped = true)

    fun reconcileInventoryUnits(context: Context): NativeSectionResult =
        post(context, "/api/inventory/unit-tracking/reconcile", JSONObject(), scoped = true)

    fun openOrderScan(context: Context, code: String, scanContext: String): NativeSectionResult =
        post(
            context,
            "/api/inventory/unit-tracking/order-scan/open",
            JSONObject()
                .put("code", code)
                .put("context", scanContext)
                .put("deviceId", deviceId(context)),
            scoped = true
        )

    fun orderScanStatus(context: Context, orderId: String, scanContext: String): NativeSectionResult =
        get(
            context,
            "/api/inventory/unit-tracking/order-scan/status?orderId=${enc(orderId)}&context=${enc(scanContext)}",
            scoped = true
        )

    fun scanOrderUnit(context: Context, orderId: String, code: String, scanContext: String): NativeSectionResult =
        post(
            context,
            "/api/inventory/unit-tracking/order-scan/unit",
            JSONObject()
                .put("orderId", orderId)
                .put("code", code)
                .put("context", scanContext)
                .put("deviceId", deviceId(context)),
            scoped = true
        )

    fun returnedInventoryUnits(context: Context): NativeSectionResult =
        get(context, "/api/inventory/unit-tracking/returns?limit=500", scoped = true)

    fun dispositionReturnedUnit(
        context: Context,
        code: String,
        disposition: String,
        reason: String = ""
    ): NativeSectionResult =
        post(
            context,
            "/api/inventory/unit-tracking/returns/disposition",
            JSONObject()
                .put("code", code)
                .put("disposition", disposition)
                .put("reason", reason)
                .put("deviceId", deviceId(context)),
            scoped = true
        )

    fun adjustInventory(
        context: Context,
        productId: String,
        delta: Double,
        stockDate: String,
        supplierId: String?,
        note: String
    ): NativeSectionResult {
        val scope = scope(context)
        val body = JSONObject()
            .put("clientId", scope.clientId)
            .put("productId", productId)
            .put("delta", delta)
            .put("stockDate", stockDate)
            .put("note", note)
        if (scope.storeId.isNotBlank()) body.put("storeId", scope.storeId)
        if (!supplierId.isNullOrBlank()) body.put("supplierId", supplierId)
        return post(context, "/api/inventory/stock-adjust", body)
    }

    fun campaigns(context: Context, days: Int = 30): NativeSectionResult {
        val safeDays = days.coerceIn(7, 90)
        val to = LocalDate.now(ZoneId.of("Africa/Cairo"))
        val from = to.minusDays((safeDays - 1).toLong())
        return get(
            context,
            "/api/integrations/meta-ads/campaign-hub?from=${from}&to=${to}",
            scoped = true
        )
    }

    fun syncCampaigns(context: Context, days: Int = 30): NativeSectionResult {
        val body = JSONObject().put("days", days.coerceIn(7, 90))
        return post(context, "/api/integrations/meta-ads/expert-sync", body, scoped = true)
    }

    fun wallet(context: Context): Map<String, NativeSectionResult> = linkedMapOf(
        // v127 subscription access is the authoritative client billing source.
        // Do not mix it with the legacy-compatible /api/wallet fee fields.
        "access" to get(context, "/api/subscription/access"),
        "log" to get(context, "/api/wallet/log?limit=150")
    )

    fun integrations(context: Context): NativeSectionResult =
        get(context, "/api/integrations/readiness", scoped = true)

    fun createIntegration(context: Context, provider: String, storeName: String): NativeSectionResult =
        post(context, "/api/integrations/connections", JSONObject().put("provider", provider).put("storeName", storeName))

    fun saveIntegrationSecret(context: Context, connectionId: String, secret: String, value: String): NativeSectionResult =
        put(context, "/api/integration-secrets/${enc(connectionId)}/${enc(secret)}", JSONObject().put("value", value))

    fun validateIntegration(context: Context, connectionId: String, payload: JSONObject = JSONObject()): NativeSectionResult =
        post(context, "/api/integrations/connections/${enc(connectionId)}/validate", payload)

    fun validateJt(context: Context): NativeSectionResult {
        val scope = scope(context)
        if (scope.clientId.isBlank()) return NativeSectionResult(false, "تعذر تحديد حساب العميل")
        return post(context, "/api/jt/validate-auth", JSONObject().put("clientId", scope.clientId))
    }

    fun removeIntegration(context: Context, connectionId: String): NativeSectionResult =
        delete(context, "/api/integrations/connections/${enc(connectionId)}")

    fun stores(context: Context): NativeSectionResult {
        val scope = scope(context)
        if (scope.clientId.isBlank()) return NativeSectionResult(false, "تعذر تحديد حساب العميل")
        return get(context, "/api/my-store-context?clientId=${enc(scope.clientId)}")
    }

    private fun scopedPath(context: Context, path: String): String = scopedPath(scope(context), path)

    private fun scopedPath(scope: ScopeInfo, path: String): String {
        if (scope.clientId.isBlank()) return path
        val separator = if (path.contains("?")) "&" else "?"
        return buildString {
            append(path)
            append(separator).append("clientId=").append(enc(scope.clientId))
            if (scope.storeId.isNotBlank()) append("&storeId=").append(enc(scope.storeId))
        }
    }

    private fun request(
        context: Context,
        method: String,
        path: String,
        body: JSONObject? = null
    ): NativeSectionResult {
        val cookie = KunApi.sessionCookie(context)
            ?: return NativeSectionResult(false, "سجّل الدخول أولاً", 401)
        return runCatching {
            val connection = (URL(BASE_URL + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                instanceFollowRedirects = false
                connectTimeout = 12_000
                readTimeout = 30_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Cookie", cookie)
                setRequestProperty("X-Kun-Mobile", "native-android/${BuildConfig.VERSION_NAME}")
                if (body != null) doOutput = true
            }
            val (code, text) = try {
                if (body != null) {
                    connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                }
                val status = connection.responseCode
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                status to stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            } finally {
                connection.disconnect()
            }
            if (code == 401) KunApi.onUnauthorized(context, cookie)

            val obj = runCatching { JSONObject(text) }.getOrNull()
            val array = if (obj == null) runCatching { JSONArray(text) }.getOrNull() else null
            val message = obj?.optString("error").orEmpty()
                .ifBlank { obj?.optString("message").orEmpty() }
                .ifBlank {
                    if (code in 200..299) "" else "تعذر تنفيذ الطلب (HTTP $code)"
                }
            NativeSectionResult(code in 200..299, message, code, obj, array)
        }.getOrElse {
            NativeSectionResult(false, "تعذر الاتصال بكن أونلاين")
        }
    }

    private fun deviceId(context: Context): String =
        runCatching { Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty() }
            .getOrDefault("")

    private fun enc(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
}
