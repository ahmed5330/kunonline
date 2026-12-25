package com.kunonline.callerid

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId

data class CsStoreUi(
    val id: String,
    val name: String,
    val code: String,
    val role: String
)

data class CsOrderUi(
    val id: String,
    val clientId: String,
    val storeId: String,
    val storeName: String,
    val ref: String,
    val date: String,
    val createdAt: String,
    val name: String,
    val phone: String,
    val gov: String,
    val address: String,
    val product: String,
    val productId: String,
    val variantId: String,
    val productNote: String,
    val qty: Int,
    val unitPrice: Double,
    val total: Double,
    val source: String,
    val customerNote: String,
    val awb: String,
    val state: String,
    val checkpoint: String,
    val deferUntil: String,
    val stockBatchId: String,
    val stockBatchName: String,
    val stockAllocationStatus: String,
    val contactCount: Int,
    val latestInternalNote: String,
    val returnedFromDeferredToday: Boolean,
    val history: JSONArray,
    val contactLog: JSONArray,
    val raw: JSONObject,
    val productLines: JSONArray = JSONArray(),
    val groupNotes: JSONArray = JSONArray(),
    val paymentStatus: String = "unknown"
)

data class CustomerServiceBoardResult(
    val ok: Boolean,
    val message: String,
    val clientId: String = "",
    val role: String = "",
    val stores: List<CsStoreUi> = emptyList(),
    val selectedStoreId: String = "",
    val orders: List<CsOrderUi> = emptyList(),
    val stateLabels: Map<String, String> = emptyMap(),
    val total: Int = 0,
    val hasMore: Boolean = false,
    val offset: Int = 0
)

data class CustomerServiceJsonResult(    val ok: Boolean,
    val message: String,
    val data: JSONObject = JSONObject()
)

data class CustomerServiceEditorData(
    val ok: Boolean,
    val message: String,
    val clientId: String = "",
    val details: JSONObject = JSONObject(),
    val catalog: JSONArray = JSONArray(),
    val historyOrder: JSONObject = JSONObject()
)

object KunCustomerServiceApi {
    private const val BASE_URL = "https://app.kun-online.com"
    /** Orders per page on the customer-service board (card view). */
    const val CARD_PAGE_SIZE = 40
    // Cursor for the lightweight new-order tail (separate from the notification cursor).
    private const val LIVE_PREFS = "kun_cs_live_orders"
    // Preserve the already parsed board while the authenticated sync cursor is unchanged.
    @Volatile private var boardCacheKey = ""
    @Volatile private var boardCacheRevision = -1
    @Volatile private var boardCache: CustomerServiceBoardResult? = null

    private data class HttpResult(val code: Int, val body: String)

    private fun request(method: String, path: String, cookie: String, body: JSONObject? = null): HttpResult {
        val connection = (URL(BASE_URL + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            connectTimeout = 10000
            readTimeout = 20000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("X-Kun-Mobile", "native-android/${BuildConfig.VERSION_NAME}")
            setRequestProperty("Cookie", cookie)
            if (body != null) doOutput = true
        }
        return try {
            if (body != null) connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            HttpResult(code, text)
        } finally {
            connection.disconnect()
        }
    }

    private fun cookie(context: Context): String? = KunApi.sessionCookie(context)

    private fun enc(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    private fun json(result: HttpResult): JSONObject = runCatching { JSONObject(result.body) }.getOrDefault(JSONObject())

    private fun errorMessage(result: HttpResult, fallback: String): String {
        val root = json(result)
        return root.optString("error").ifBlank { root.optString("message") }.ifBlank { fallback }
    }

    private fun authFailure(context: Context, cookie: String, result: HttpResult, fallback: String): CustomerServiceJsonResult {
        if (result.code == 401) {
            KunApi.onUnauthorized(context, cookie)
            return CustomerServiceJsonResult(false, "انتهت الجلسة — سجّل الدخول مرة أخرى")
        }
        return CustomerServiceJsonResult(false, errorMessage(result, fallback))
    }

    fun clearAll(context: Context) {
        boardCacheKey = ""
        boardCacheRevision = -1
        boardCache = null
        resetLiveCursor(context)
    }

    private fun boardScopeCacheKey(session: String, clientId: String, storeId: String, state: String): String =
        "$session|$clientId|$storeId|$state"

    private fun resolveClientId(context: Context, cookie: String): String = KunApi.resolveScope(cookie, context).clientId

    /**
     * Instant in-process read for an already verified tenant/store selection.
     * Never uses an old board if the account, store, filter or date revision changed.
     * Live server ACL checks still happen on the subsequent refresh.
     */
    private fun parseBoardRoot(root: JSONObject, clientId: String): CustomerServiceBoardResult {
        val stores = buildList {
            val array = root.optJSONArray("stores") ?: JSONArray()
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                add(CsStoreUi(item.optString("id"), item.optString("name"), item.optString("code"), item.optString("role")))
            }
        }
        val labels = buildMap {
            val obj = root.optJSONObject("stateLabels") ?: JSONObject()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                put(key, obj.optString(key))
            }
        }
        val orders = MobileDateFilterState.filterCustomerServiceOrders(buildList {
            val array = root.optJSONArray("orders") ?: JSONArray()
            for (i in 0 until array.length()) array.optJSONObject(i)?.let { add(parseOrder(it)) }
        })
        val parsedBoard = CustomerServiceBoardResult(
            ok = true,
            message = "تم تحميل خدمة العملاء",
            clientId = root.optString("clientId").ifBlank { clientId },
            role = root.optString("role"),
            stores = stores,
            selectedStoreId = root.optString("selectedStoreId"),
            orders = orders,
            stateLabels = labels,
            total = root.optInt("total", orders.size),
            hasMore = root.optBoolean("hasMore", false),
            offset = root.optInt("offset", 0)
        )
        return parsedBoard
    }

    /** Offline snapshot becomes readable only after the selected store is verified for this session. */
    fun cachedBoardFromDisk(context: Context, storeId: String = "", state: String = "pending"): CustomerServiceBoardResult? {
        val started = System.currentTimeMillis()
        val session = cookie(context) ?: return null
        val verified = KunApi.cachedStoreOptions(context) ?: return null
        val client = verified.current.clientId
        if (client.isBlank()) return null
        val selected = if (storeId.isNotBlank()) storeId else verified.current.storeId
        if (selected.isNotBlank() && verified.stores.none { it.clientId == client && it.storeId == selected }) return null
        val saved = MobileBoardSnapshotCache.loadWithMeta(context, session, client, selected, state) ?: return null
        if (cookie(context) != session) return null
        val parsed = parseBoardRoot(saved.first, client).takeIf { it.ok && it.clientId == client } ?: return null
        val readMs = System.currentTimeMillis() - started
        CsBoardMetrics.recordOpen(
            context, readMs,
            (System.currentTimeMillis() - saved.second).coerceAtLeast(0L),
            parsed.orders.size, saved.third
        )
        return parsed
    }

    fun cachedBoard(context: Context, storeId: String = "", state: String = "pending"): CustomerServiceBoardResult? {
        val session = cookie(context) ?: return null
        val verified = KunApi.cachedStoreOptions(context) ?: return null
        val selected = if (storeId.isNotBlank()) storeId else verified.current.storeId
        val client = verified.current.clientId
        if (client.isBlank()) return null
        val expectedKey = boardScopeCacheKey(session, client, selected, state)
        val cached = boardCache
        return cached?.takeIf {
            it.ok && boardCacheKey == expectedKey &&
                boardCacheRevision == MobileDateFilterState.revision &&
                it.clientId == client
        }
    }

    @Synchronized fun fetchBoard(
        context: Context,
        storeId: String = "",
        state: String = "pending",
        offset: Int = 0,
        limit: Int = CARD_PAGE_SIZE
    ): CustomerServiceBoardResult {
        val cookie = cookie(context) ?: return CustomerServiceBoardResult(false, "سجّل الدخول أولاً")
        return runCatching {
            val clientId = resolveClientId(context, cookie)
            if (clientId.isBlank()) return CustomerServiceBoardResult(false, "تعذر تحديد حساب المتجر")
            // Follow the currently selected store unless the agent chooses a
            // different store explicitly in the Customer Service filters.
            val selected = if (storeId.isNotBlank()) storeId else KunApi.resolveScope(cookie, context).storeId
            val path = buildString {
                append("/api/customer-service?clientId=${enc(clientId)}")
                if (selected.isNotBlank()) append("&storeId=${enc(selected)}")
                append("&state=${enc(state)}")
                // Card view returns the fields the list draws plus its counters, paged: a
                // 592-order queue used to arrive as one ~700 KB response before anything showed.
                append("&view=cards&limit=$limit&offset=$offset")
            }
            val synced = MobileSyncClient.fetch(cookie, path)
            if (KunApi.sessionCookie(context) != cookie) return CustomerServiceBoardResult(false, "تغيّرت جلسة الحساب")
            if (synced.code == 401) {
                KunApi.onUnauthorized(context, cookie)
                return CustomerServiceBoardResult(false, "انتهت الجلسة — سجّل الدخول مرة أخرى")
            }
            if (synced.code == 403) {
                MobileBoardSnapshotCache.clear(context)
            }
            if (synced.code !in 200..299) {
                val err = synced.body.optString("error").ifBlank { synced.body.optString("message") }
                return CustomerServiceBoardResult(false, err.ifBlank { "تعذر تحميل خدمة العملاء" })
            }
            val key = boardScopeCacheKey(cookie, clientId, selected, state)
            val revision = MobileDateFilterState.revision
            if (offset == 0 && !synced.changed && boardCacheKey == key && boardCacheRevision == revision && boardCache != null) {
                return requireNotNull(boardCache)
            }
            val root = synced.body
            val parsedBoard = parseBoardRoot(root, clientId)
            if (synced.changed && parsedBoard.clientId == clientId) {
                MobileBoardSnapshotCache.save(context, cookie, clientId, selected, state, root)
            }
            if (offset == 0) {
                boardCacheKey = key
                boardCacheRevision = revision
                boardCache = parsedBoard
            }
            parsedBoard
        }.getOrElse { CustomerServiceBoardResult(false, "تعذر الاتصال بخدمة العملاء") }
    }

    /**
     * Refresh the saved board while the app is closed.
     *
     * The new-order feed keeps the notification honest, but the customer-service queue itself is a
     * different endpoint. Reading its first page once a minute from the monitor service means the
     * agent opens the app to a queue that is already current instead of a day-old snapshot.
     */
    @Synchronized fun refreshCacheInBackground(context: Context): Boolean {
        val started = System.currentTimeMillis()
        val cookie = cookie(context) ?: return false
        val verified = KunApi.cachedStoreOptions(context) ?: return false
        val client = verified.current.clientId
        if (client.isBlank()) return false
        val selected = verified.current.storeId
        val state = "pending"
        val path = buildString {
            append("/api/customer-service?clientId=${enc(client)}")
            if (selected.isNotBlank()) append("&storeId=${enc(selected)}")
            append("&state=${enc(state)}&view=cards&limit=${CARD_PAGE_SIZE}&offset=0")
        }
        val synced = runCatching { MobileSyncClient.fetch(cookie, path) }.getOrNull()
            ?: run {
                CsBoardMetrics.recordBackground(context, false, System.currentTimeMillis() - started)
                return false
            }
        if (synced.code !in 200..299) {
            if (synced.code == 401) KunApi.onUnauthorized(context, cookie)
            else if (synced.code == 403) MobileBoardSnapshotCache.clear(context)
            CsBoardMetrics.recordBackground(context, false, System.currentTimeMillis() - started)
            return false
        }
        if (!synced.changed) {
            // Nothing moved on the server: the saved copy is still the current one.
            CsBoardMetrics.recordBackground(context, true, System.currentTimeMillis() - started)
            return true
        }
        val root = runCatching { JSONObject(synced.body.toString()) }.getOrNull()
        if (root == null || !root.optBoolean("ok", true)) {
            CsBoardMetrics.recordBackground(context, false, System.currentTimeMillis() - started)
            return false
        }
        val saved = MobileBoardSnapshotCache.save(context, cookie, client, selected, state, root)
        CsBoardMetrics.recordBackground(context, saved, System.currentTimeMillis() - started)
        return saved
    }

    /**
     * Live tail of the new-order feed for the customer-service screen.
     *
     * The full board is ~700 KB for a big queue and takes ~2 s of server work, so polling it every
     * few seconds is what made this screen feel slow. This reads the same cursor feed the order
     * notification already uses (a few hundred bytes) and returns only the orders created since the
     * last check: a brand-new order can be shown at once, and the heavy board is only re-read when
     * something really changed. It keeps its own cursor; sharing the notification cursor would make
     * the notification poller skip orders.
     */
    @Synchronized fun pollNewOrders(context: Context): List<CsOrderUi> {
        val cookie = cookie(context) ?: return emptyList()
        val scope = KunApi.resolveScope(cookie, context)
        if (scope.clientId.isBlank()) return emptyList()
        val prefs = context.getSharedPreferences(LIVE_PREFS, Context.MODE_PRIVATE)
        val session = MessageDigest.getInstance("SHA-256")
            .digest("$cookie|${scope.clientId}|${scope.storeId}".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(20)
        val after = prefs.getString("after_$session", null)
        val path = if (after == null) "/api/mobile/order-alerts" else
            "/api/mobile/order-alerts?after=${enc(after)}&afterId=" +
                enc(prefs.getString("id_$session", "").orEmpty())
        val response = runCatching { request("GET", path, cookie) }.getOrNull() ?: return emptyList()
        if (response.code == 401) {
            KunApi.onUnauthorized(context, cookie)
            return emptyList()
        }
        if (response.code == 400) {
            prefs.edit().remove("after_$session").remove("id_$session").apply()
            return emptyList()
        }
        if (response.code !in 200..299 || KunApi.sessionCookie(context) != cookie) return emptyList()
        val root = json(response)
        if (!root.optBoolean("ok")) return emptyList()
        val nextAfter = root.optString("nextAfter")
        if (nextAfter.isBlank()) return emptyList()
        val rows = root.optJSONArray("orders")
        val fresh = buildList {
            if (rows != null) for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                csOrderFromAlert(row)?.let { add(it) }
            }
        }
        prefs.edit()
            .putString("after_$session", nextAfter)
            .putString("id_$session", root.optString("nextId"))
            .apply()
        return fresh
    }

    /** Forget the live cursor (logout or store switch) so another store's orders are never replayed. */
    fun resetLiveCursor(context: Context) {
        context.getSharedPreferences(LIVE_PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

    fun fetchHistory(context: Context, orderId: String, selectedClientId: String = "", selectedStoreId: String = ""): CustomerServiceJsonResult = withClient(context, selectedClientId) { cookie, clientId ->
        val storeParam = if (selectedStoreId.isBlank()) "" else "&storeId=${enc(selectedStoreId)}"
        val response = request("GET", "/api/customer-service/orders/${enc(orderId)}/history?clientId=${enc(clientId)}$storeParam", cookie)
        if (response.code !in 200..299) return@withClient authFailure(context, cookie, response, "تعذر تحميل سجل الأوردر")
        CustomerServiceJsonResult(true, "تم تحميل السجل", json(response))
    }

    fun updateState(
        context: Context,
        orderId: String,
        state: String,
        deferUntil: String = "",
        stockBatchId: String = "",
        cancelReason: String = "",
        selectedClientId: String = "",
        returnType: String = "full",
        selectedStoreId: String = ""
    ): CustomerServiceJsonResult =
        withClient(context, selectedClientId) { cookie, clientId ->
            if (state == "shipped") return@withClient CustomerServiceJsonResult(false, "إرسال الطلب للشحن يتطلب إنشاء بوليصة J&T الرسمية. استخدم زر إرسال إلى J&T.")
            if (state == "cancelled" && cancelReason.isBlank()) return@withClient CustomerServiceJsonResult(false, "اكتب سبب إلغاء الطلب أولًا")
            val reason = cancelReason.trim()
            if ((state == "cancelled" || state == "returned") && reason.length < 2) {
                val msg = if (state == "returned") "اكتب سبب المرتجع أولًا (حرفين على الأقل)" else "اكتب سبب إلغاء الطلب أولًا (حرفين على الأقل)"
                return@withClient CustomerServiceJsonResult(false, msg)
            }
            val payload = JSONObject().put("clientId", clientId).put("state", state)
            if (selectedStoreId.isNotBlank()) payload.put("storeId", selectedStoreId)
            if (state == "cancelled" || state == "returned") {
                if (state == "cancelled") payload.put("cancelReason", reason)
                payload.put("reason", reason)
                    .put("outcomeReason", reason)
                    .put("sourceSection", "customer-service")
                if (state == "returned") payload.put("returnType", returnType.ifBlank { "full" })
            }
            if (deferUntil.isNotBlank()) payload.put("deferUntil", deferUntil)
            if (stockBatchId.isNotBlank()) payload.put("stockBatchId", stockBatchId)
            val storeParam = if (selectedStoreId.isBlank()) "" else "&storeId=${enc(selectedStoreId)}"
            val response = request("PATCH", "/api/customer-service/orders/${enc(orderId)}/state?clientId=${enc(clientId)}$storeParam", cookie, payload)
            if (response.code !in 200..299) return@withClient authFailure(context, cookie, response, "تعذر تغيير حالة الأوردر")
            CustomerServiceJsonResult(true, "تم تحديث حالة الأوردر", json(response))
        }

    /**
     * Explicit carrier action shared with Native Printing. Only the official
     * print response can mark an order shipped; a generic status PATCH cannot.
     * Repeating after a print error reuses the existing queued/AWB shipment.
     */
    fun shipOrder(context: Context, orderId: String, storeId: String = ""): CustomerServiceJsonResult {
        val queued = NativeSectionsApi.queueJt(context, orderId, storeId)
        if (!queued.ok) return CustomerServiceJsonResult(false, queued.message.ifBlank { "تعذر تجهيز الشحنة في J&T" })
        val printed = NativeSectionsApi.printJt(context, orderId, storeId)
        if (!printed.ok) return CustomerServiceJsonResult(false, printed.message.ifBlank { "تعذر إصدار البوليصة من J&T؛ جرّب إعادة المحاولة لنفس الشحنة" })
        val result = printed.obj ?: JSONObject()
        if (result.optString("state") != "shipped" || result.optString("awb").isBlank() || result.optString("url").isBlank()) {
            return CustomerServiceJsonResult(false, "لم يتم تأكيد إصدار البوليصة الرسمية؛ حدّث الطلب قبل المحاولة مجددًا")
        }
        return CustomerServiceJsonResult(true, "تم إرسال الطلب إلى J&T ونقله إلى جاري الشحن", result)
    }

    fun addNote(context: Context, orderId: String, note: String, selectedClientId: String = "", selectedStoreId: String = ""): CustomerServiceJsonResult = withClient(context, selectedClientId) { cookie, clientId ->
        val payload = JSONObject().put("clientId", clientId).put("note", note)
        if (selectedStoreId.isNotBlank()) payload.put("storeId", selectedStoreId)
        val storeParam = if (selectedStoreId.isBlank()) "" else "&storeId=${enc(selectedStoreId)}"
        val response = request("POST", "/api/customer-service/orders/${enc(orderId)}/notes?clientId=${enc(clientId)}$storeParam", cookie, payload)
        if (response.code !in 200..299) return@withClient authFailure(context, cookie, response, "تعذر إضافة الملاحظة")
        CustomerServiceJsonResult(true, "تمت إضافة الملاحظة", json(response))
    }

    fun claimContact(context: Context, orderId: String, selectedClientId: String = "", selectedStoreId: String = ""): CustomerServiceJsonResult =
        withClient(context, selectedClientId) { cookie, clientId ->
            val payload = JSONObject().put("clientId", clientId)
            if (selectedStoreId.isNotBlank()) payload.put("storeId", selectedStoreId)
            val storeParam = if (selectedStoreId.isBlank()) "" else "&storeId=${enc(selectedStoreId)}"
            val response = request("POST", "/api/customer-service/orders/${enc(orderId)}/claim-contact?clientId=${enc(clientId)}$storeParam", cookie, payload)
            if (response.code !in 200..299) return@withClient authFailure(context, cookie, response, "تعذر نقل الأوردر إلى جاري التواصل")
            CustomerServiceJsonResult(true, "الأوردر في جاري التواصل حتى يتم التأكيد أو اختيار العميل لا يرد", json(response))
        }

    fun logContact(context: Context, orderId: String, channel: String = "phone", intent: String = "contact", direction: String = "", selectedClientId: String = "", selectedStoreId: String = ""): CustomerServiceJsonResult =
        withClient(context, selectedClientId) { cookie, clientId ->
            val payload = JSONObject().put("clientId", clientId).put("channel", channel).put("intent", intent)
                .put("direction", direction)
            if (selectedStoreId.isNotBlank()) payload.put("storeId", selectedStoreId)
            val storeParam = if (selectedStoreId.isBlank()) "" else "&storeId=${enc(selectedStoreId)}"
            val response = request("POST", "/api/customer-service/orders/${enc(orderId)}/contact?clientId=${enc(clientId)}$storeParam", cookie, payload)
            if (response.code !in 200..299) return@withClient authFailure(context, cookie, response, "تعذر تسجيل التواصل")
            CustomerServiceJsonResult(true, "تم تسجيل التواصل", json(response))
        }

    fun saveAwb(context: Context, orderId: String, awb: String, selectedClientId: String = "", selectedStoreId: String = ""): CustomerServiceJsonResult = withClient(context, selectedClientId) { cookie, clientId ->
        val payload = JSONObject().put("clientId", clientId).put("awb", awb)
        if (selectedStoreId.isNotBlank()) payload.put("storeId", selectedStoreId)
        val storeParam = if (selectedStoreId.isBlank()) "" else "&storeId=${enc(selectedStoreId)}"
        val response = request("PATCH", "/api/customer-service/orders/${enc(orderId)}/awb?clientId=${enc(clientId)}$storeParam", cookie, payload)
        if (response.code !in 200..299) return@withClient authFailure(context, cookie, response, "تعذر حفظ رقم البوليصة")
        CustomerServiceJsonResult(true, "تم حفظ رقم البوليصة", json(response))
    }

    fun logWhatsapp(context: Context, orderId: String, template: String = "other", selectedClientId: String = "", selectedStoreId: String = ""): CustomerServiceJsonResult = withClient(context, selectedClientId) { cookie, clientId ->
        val payload = JSONObject().put("clientId", clientId).put("template", template)
        if (selectedStoreId.isNotBlank()) payload.put("storeId", selectedStoreId)
        val storeParam = if (selectedStoreId.isBlank()) "" else "&storeId=${enc(selectedStoreId)}"
        val response = request("POST", "/api/customer-service/orders/${enc(orderId)}/whatsapp-log?clientId=${enc(clientId)}$storeParam", cookie, payload)
        if (response.code !in 200..299) return@withClient authFailure(context, cookie, response, "تعذر تسجيل واتساب")
        CustomerServiceJsonResult(true, "تم تسجيل واتساب", json(response))
    }

    fun deleteOrder(context: Context, orderId: String, selectedClientId: String = "", selectedStoreId: String = ""): CustomerServiceJsonResult = withClient(context, selectedClientId) { cookie, clientId ->
        val storeParam = if (selectedStoreId.isBlank()) "" else "&storeId=${enc(selectedStoreId)}"
        val response = request("DELETE", "/api/customer-service/orders/${enc(orderId)}/delete?clientId=${enc(clientId)}$storeParam", cookie)
        if (response.code !in 200..299) return@withClient authFailure(context, cookie, response, "تعذر حذف الأوردر")
        CustomerServiceJsonResult(true, "تم حذف الأوردر", json(response))
    }

    /** Live one-request read for the active caller overlay; no catalog or mutation. */
    fun fetchOrderDetails(context: Context, orderId: String, selectedClientId: String = "", selectedStoreId: String = ""): CustomerServiceJsonResult {
        val cookie = cookie(context) ?: return CustomerServiceJsonResult(false, "سجّل الدخول أولاً")
        return runCatching {
            val clientId = selectedClientId.ifBlank { resolveClientId(context, cookie) }
            if (clientId.isBlank()) return CustomerServiceJsonResult(false, "تعذر تحديد حساب المتجر")
            val storeParam = if (selectedStoreId.isBlank()) "" else "&storeId=${enc(selectedStoreId)}"
            val response = request("GET", "/api/orders/${enc(orderId)}/details?clientId=${enc(clientId)}$storeParam", cookie)
            if (KunApi.sessionCookie(context) != cookie) return CustomerServiceJsonResult(false, "تغيّرت جلسة الحساب")
            if (response.code !in 200..299) return authFailure(context, cookie, response, "تعذر تحميل تفاصيل الطلب")
            CustomerServiceJsonResult(true, "تم تحميل تفاصيل الطلب", json(response))
        }.getOrElse { CustomerServiceJsonResult(false, "تعذر الاتصال بكن أونلاين") }
    }

    fun fetchEditorData(context: Context, orderId: String, selectedStoreId: String = "", requireHistory: Boolean = false, selectedClientId: String = ""): CustomerServiceEditorData {
        val cookie = cookie(context) ?: return CustomerServiceEditorData(false, "سجّل الدخول أولاً")
        return runCatching {
            // A global search result carries its own tenant and store scope.
            // The server rechecks membership against user_store_access on every read.
            val clientId = selectedClientId.ifBlank { resolveClientId(context, cookie) }
            if (clientId.isBlank()) return CustomerServiceEditorData(false, "تعذر تحديد حساب المتجر")
            val storeParam = if (selectedStoreId.isBlank()) "" else "&storeId=${enc(selectedStoreId)}"
            val detailsResponse = request("GET", "/api/orders/${enc(orderId)}/details?clientId=${enc(clientId)}$storeParam", cookie)
            if (detailsResponse.code == 401) {
                KunApi.onUnauthorized(context, cookie)
                return CustomerServiceEditorData(false, "انتهت الجلسة — سجّل الدخول مرة أخرى")
            }
            if (detailsResponse.code !in 200..299) return CustomerServiceEditorData(false, errorMessage(detailsResponse, "تعذر تحميل تفاصيل الأوردر"))
            val historyResponse = request("GET", "/api/customer-service/orders/${enc(orderId)}/history?clientId=${enc(clientId)}$storeParam", cookie)
            if (historyResponse.code == 401) {
                KunApi.onUnauthorized(context, cookie)
                return CustomerServiceEditorData(false, "انتهت الجلسة — سجّل الدخول مرة أخرى")
            }
            if (requireHistory && historyResponse.code !in 200..299) return CustomerServiceEditorData(false, errorMessage(historyResponse, "تعذر تحميل سجل J&T؛ حاول مجددًا قبل تعديل الشحن"))
            val historyOrder = if (historyResponse.code in 200..299) json(historyResponse).optJSONObject("order") ?: JSONObject() else JSONObject()
            val details = json(detailsResponse)
            val storeId = details.optJSONObject("order")?.optString("storeId").orEmpty()
            val catalogPath = buildString {
                append("/api/catalog/products?clientId=${enc(clientId)}")
                if (storeId.isNotBlank()) append("&storeId=${enc(storeId)}")
            }
            val catalogResponse = request("GET", catalogPath, cookie)
            val catalog = if (catalogResponse.code in 200..299) json(catalogResponse).optJSONArray("products") ?: JSONArray() else JSONArray()
            CustomerServiceEditorData(true, "تم تحميل بيانات التعديل", clientId, details, catalog, historyOrder)
        }.getOrElse { CustomerServiceEditorData(false, "تعذر تحميل بيانات التعديل") }
    }

    fun editOrder(context: Context, orderId: String, payload: JSONObject, selectedClientId: String = "", selectedStoreId: String = ""): CustomerServiceJsonResult {
        val cookie = cookie(context) ?: return CustomerServiceJsonResult(false, "سجّل الدخول أولاً")
        return runCatching {
            val clientId = selectedClientId.ifBlank { resolveClientId(context, cookie) }
            if (clientId.isBlank()) return CustomerServiceJsonResult(false, "تعذر تحديد حساب المتجر")
            val storeParam = if (selectedStoreId.isBlank()) "" else "&storeId=${enc(selectedStoreId)}"
            payload.put("clientId", clientId)
            if (selectedStoreId.isNotBlank()) payload.put("storeId", selectedStoreId)
            val response = request("PATCH", "/api/customer-service/orders/${enc(orderId)}/edit?clientId=${enc(clientId)}$storeParam", cookie, payload)
            if (response.code !in 200..299) return authFailure(context, cookie, response, "تعذر حفظ تعديلات الأوردر")
            CustomerServiceJsonResult(true, "تم تعديل الأوردر", json(response))
        }.getOrElse { CustomerServiceJsonResult(false, "تعذر الاتصال بكن أونلاين") }
    }

    private inline fun withClient(context: Context, selectedClientId: String = "", block: (String, String) -> CustomerServiceJsonResult): CustomerServiceJsonResult {
        val cookie = cookie(context) ?: return CustomerServiceJsonResult(false, "سجّل الدخول أولاً")
        return runCatching {
            val clientId = selectedClientId.ifBlank { resolveClientId(context, cookie) }
            if (clientId.isBlank()) return CustomerServiceJsonResult(false, "تعذر تحديد حساب المتجر")
            block(cookie, clientId)
        }.getOrElse { CustomerServiceJsonResult(false, "تعذر الاتصال بكن أونلاين") }
    }

    private fun parseOrder(o: JSONObject): CsOrderUi = CsOrderUi(
        id = o.optString("id"),
        clientId = o.optString("clientId"),
        storeId = o.optString("storeId"),
        storeName = o.optString("storeName"),
        ref = o.optString("ref").ifBlank { o.optString("id") },
        date = o.optString("date"),
        createdAt = o.optString("createdAt"),
        name = o.optString("name"),
        phone = o.optString("phone"),
        gov = o.optString("gov"),
        address = o.optString("address"),
        product = o.optString("product"),
        productId = o.optString("productId"),
        variantId = o.optString("variantId"),
        productNote = o.optString("productNote"),
        qty = o.optInt("qty", 1).coerceAtLeast(1),
        unitPrice = o.optDouble("unitPrice", 0.0),
        total = o.optDouble("total", 0.0),
        source = o.optString("source"),
        customerNote = o.optString("customerNote"),
        awb = o.optString("awb"),
        state = o.optString("state").ifBlank { "pending" },
        checkpoint = o.optString("checkpoint"),
        deferUntil = o.optString("deferUntil"),
        stockBatchId = o.optString("stockBatchId"),
        stockBatchName = o.optString("stockBatchName"),
        stockAllocationStatus = o.optString("stockAllocationStatus"),
        contactCount = o.optInt("contactCount", o.optJSONArray("contactLog")?.length() ?: 0),
        latestInternalNote = o.optString("latestInternalNote"),
        returnedFromDeferredToday = o.optBoolean("returnedFromDeferredToday", false),
        history = o.optJSONArray("history") ?: JSONArray(),
        contactLog = o.optJSONArray("contactLog") ?: JSONArray(),
        raw = o,
        productLines = o.optJSONArray("productLines") ?: JSONArray(),
        groupNotes = o.optJSONArray("groupNotes") ?: JSONArray(),
        paymentStatus = o.optString("paymentStatus", "unknown")
    )
}

/**
 * Card row built from the lightweight new-order feed, shown the moment an order lands and
 * replaced a second later by the full board row (contact count, payment state, notes).
 */
internal fun csOrderFromAlert(row: JSONObject): CsOrderUi? {
    val id = row.optString("id")
    val clientId = row.optString("clientId")
    val storeId = row.optString("storeId")
    if (id.isBlank() || clientId.isBlank() || storeId.isBlank()) return null
    val createdAt = row.optString("createdAt")
    val cairoDate = runCatching {
        Instant.parse(createdAt).atZone(ZoneId.of("Africa/Cairo")).toLocalDate().toString()
    }.getOrElse { createdAt.take(10) }
    return CsOrderUi(
        id = id,
        clientId = clientId,
        storeId = storeId,
        storeName = row.optString("storeName").ifBlank { "متجر" },
        ref = row.optString("ref"),
        date = cairoDate,
        createdAt = createdAt,
        name = row.optString("customerName"),
        phone = row.optString("customerPhone"),
        gov = row.optString("governorate"),
        address = "",
        product = row.optString("productName"),
        productId = "",
        variantId = "",
        productNote = row.optString("productNote"),
        qty = row.optInt("quantity", 1).coerceAtLeast(1),
        unitPrice = 0.0,
        total = row.optDouble("total", 0.0),
        source = "",
        customerNote = "",
        awb = "",
        state = "pending",
        checkpoint = "",
        deferUntil = "",
        stockBatchId = "",
        stockBatchName = "",
        stockAllocationStatus = "",
        contactCount = 0,
        latestInternalNote = "",
        returnedFromDeferredToday = false,
        history = JSONArray(),
        contactLog = JSONArray(),
        raw = row,
        paymentStatus = "unknown"
    )
}
