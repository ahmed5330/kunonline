package com.kunonline.callerid

import androidx.compose.foundation.background
import androidx.compose.ui.unit.sp
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.NumberFormat
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale


/** Preserve full Easy Orders references for search/integrations; hide them in cards. */
internal fun v23VisibleOrderRef(ref: String, source: String): String =
    if (ref.startsWith("easyorders:", true) || ref.startsWith("sheet:easyorders:", true) ||
        source.contains("easy", true) || ref.length > 28) "" else ref

/** Complete product identity on the list card: model + saved color/size/options. */
internal fun v23ProductCardSummary(product: String, productNote: String): String {
    val name = product.trim()
    val options = productNote.trim()
    if (options.isBlank() || name.contains(options, ignoreCase = true)) return name.ifBlank { "منتج بدون اسم" }
    return listOf(name, options).filter { it.isNotBlank() }.joinToString(" — ")
}

internal fun v23ProductLines(product: String, productNote: String, qty: Int, lines: JSONArray): List<String> {
    val values = buildList {
        for (i in 0 until lines.length()) {
            val item = lines.optJSONObject(i) ?: continue
            val name = item.optString("name")
            val variant = item.optString("variant")
            val quantity = item.optInt("qty", 1).coerceAtLeast(1)
            add("${v23ProductCardSummary(name, variant)} × $quantity")
        }
    }
    return if (values.isNotEmpty()) values else listOf("${v23ProductCardSummary(product, productNote)} × ${qty.coerceAtLeast(1)}")
}

/** Structured per-line product details, fetched only when the order details are opened. */
internal fun v23EnrichedProductLines(items: JSONArray): List<String> = buildList {
    for (index in 0 until items.length()) {
        val item = items.optJSONObject(index) ?: continue
        val title = item.optString("name").ifBlank { item.optString("productName") }.ifBlank { "منتج" }
        val qty = item.optInt("quantity", item.optInt("qty", 1)).coerceAtLeast(1)
        val attributes = mutableListOf<String>()
        item.optString("variantName").takeIf { it.isNotBlank() }?.let { attributes.add(it) }
        val options = item.optJSONArray("options")
        if (options != null) {
            for (optionIndex in 0 until options.length()) {
                val option = options.optJSONObject(optionIndex) ?: continue
                val label = option.optString("name")
                val value = option.optString("value")
                if (label.isNotBlank() && value.isNotBlank()) attributes.add("$label: $value")
            }
        }
        if (options == null || options.length() == 0) {
            item.optString("note").takeIf { it.isNotBlank() }?.let { attributes.add(it) }
        }
        item.optString("sku").takeIf { it.isNotBlank() }?.let { attributes.add("SKU: $it") }
        val price = item.optDouble("price", item.optDouble("unitPrice", Double.NaN))
        if (price.isFinite()) attributes.add("سعر الوحدة: $price ج.م")
        add("$title × $qty" + if (attributes.isEmpty()) "" else " — " + attributes.joinToString(" • "))
    }
}

internal fun v23CanEditShipping(awb: String, state: String): Boolean =
    awb.isBlank() && state.lowercase() !in setOf("shipping","in_shipping","shipped",
        "signed","collected","delivered","returned","cancelled","completed")

private fun v23OrderEditLabel(event: JSONObject): String {
    val editor = event.optString("byName").ifBlank { event.optString("by") }.ifBlank { "غير معروف" }
    val at = runCatching {
        Instant.parse(event.optString("at")).atZone(ZoneId.of("Africa/Cairo"))
            .format(DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm"))
    }.getOrNull()
    return "تم التعديل بواسطة: $editor" + (at?.let { " · $it" } ?: "")
}

private fun v23LastOrderEdit(history: JSONArray): JSONObject? {
    for (i in history.length()-1 downTo 0) {
        val e = history.optJSONObject(i) ?: continue
        if (e.optString("type") == "order_edit") return e
    }
    return null
}

internal fun openCustomerServiceJntEditor(context: android.content.Context, orderId: String, storeId: String) {
    runCatching {
        context.startActivity(Intent(context, CallerJntOrderEditActivity::class.java).apply {
            putExtra(CallerJntOrderEditActivity.EXTRA_ORDER_ID, orderId)
            putExtra(CallerJntOrderEditActivity.EXTRA_STORE_ID, storeId)
            putExtra(CallerJntOrderEditActivity.EXTRA_SHIPPING_ONLY, true)
        })
    }.onFailure {
        Toast.makeText(context, "تعذر فتح تعديل J&T: ${it.localizedMessage ?: "حاول مجددًا"}", Toast.LENGTH_LONG).show()
    }
}

enum class DashboardRange(val label: String) {
    TODAY("اليوم"),
    YESTERDAY("أمس"),
    CURRENT_WEEK("الأسبوع الحالي"),
    PREVIOUS_WEEK("الأسبوع الماضي"),
    CURRENT_MONTH("الشهر الحالي"),
    PREVIOUS_MONTH("الشهر الماضي")
}

internal fun v23RangeBounds(
    range: DashboardRange,
    today: LocalDate = LocalDate.now(ZoneId.of("Africa/Cairo"))
): Pair<LocalDate, LocalDate> = when (range) {
    DashboardRange.TODAY -> today to today
    DashboardRange.YESTERDAY -> today.minusDays(1) to today.minusDays(1)
    DashboardRange.CURRENT_WEEK -> {
        val start = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        start to today
    }
    DashboardRange.PREVIOUS_WEEK -> {
        val currentStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        currentStart.minusWeeks(1) to currentStart.minusDays(1)
    }
    DashboardRange.CURRENT_MONTH -> today.withDayOfMonth(1) to today
    DashboardRange.PREVIOUS_MONTH -> {
        val previous = today.minusMonths(1)
        previous.withDayOfMonth(1) to previous.withDayOfMonth(previous.lengthOfMonth())
    }
}

internal fun v23ParseOrderDate(value: String): LocalDate? {
    val raw = value.trim()
    if (raw.isBlank()) return null
    return runCatching { LocalDate.parse(raw.take(10), DateTimeFormatter.ISO_LOCAL_DATE) }.getOrNull()
        ?: runCatching { Instant.parse(raw).atZone(ZoneId.of("Africa/Cairo")).toLocalDate() }.getOrNull()
}

internal fun v23FilterOrders(
    orders: List<OrderUi>,
    range: DashboardRange,
    today: LocalDate = LocalDate.now(ZoneId.of("Africa/Cairo"))
): List<OrderUi> {
    val (start, end) = v23RangeBounds(range, today)
    return orders.filter { order ->
        val date = v23ParseOrderDate(order.date) ?: return@filter false
        !date.isBefore(start) && !date.isAfter(end)
    }
}

@Composable
fun V23Dashboard(snapshot: CommerceSnapshot, onQuickCreate: (String) -> Unit) {
    var range by remember { mutableStateOf(DashboardRange.TODAY) }
    val orders = remember(snapshot.orders, range) { v23FilterOrders(snapshot.orders, range) }
    val total = orders.sumOf { it.total }
    val aov = if (orders.isEmpty()) 0.0 else total / orders.size
    val pending = orders.count { it.state in setOf("pending", "new", "جديد") }
    val noAnswer = orders.count { it.state == "no_answer" }
    val confirmed = orders.count { it.state == "confirmed" }
    val preparing = orders.count { it.state == "preparing" }
    val shipping = orders.count { it.state in setOf("shipping", "in_shipping", "shipped") || it.checkpoint.contains("شحن") }
    val signed = orders.count { it.state == "signed" }
    val collected = orders.count { it.state == "collected" }
    val returned = orders.count { it.state == "returned" }
    val cancelled = orders.count { it.state == "cancelled" }
    val advanced = confirmed + preparing + shipping + signed + collected
    val confirmationRate = if (orders.isEmpty()) 0.0 else advanced * 100.0 / orders.size
    val collectionRate = if (orders.isEmpty()) 0.0 else collected * 100.0 / orders.size
    val topProducts = orders.filter { it.product.isNotBlank() }.groupingBy { it.product }.eachCount().entries.sortedByDescending { it.value }.take(5)
    val topGovs = orders.filter { it.gov.isNotBlank() }.groupingBy { it.gov }.eachCount().entries.sortedByDescending { it.value }.take(5)
    val sources = orders.filter { it.source.isNotBlank() }.groupingBy { it.source }.eachCount().entries.sortedByDescending { it.value }.take(5)

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("لوحة التحكم", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text("الأرقام تتغير حسب الفترة المختارة", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DashboardRange.entries.forEach { item ->
                    FilterChip(selected = range == item, onClick = { range = item }, label = { Text(item.label) })
                }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                V23Kpi("إجمالي الطلبات", orders.size.toString(), Modifier.weight(1f))
                V23Kpi("المبيعات", v23Money(total), Modifier.weight(1f))
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                V23Kpi("متوسط الطلب", v23Money(aov), Modifier.weight(1f))
                V23Kpi("نسبة التأكيد", v23Percent(confirmationRate), Modifier.weight(1f))
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                V23Kpi("نسبة التحصيل", v23Percent(collectionRate), Modifier.weight(1f))
                V23Kpi("إلغاء/مرتجع", (cancelled + returned).toString(), Modifier.weight(1f))
            }
        }
        item {
            Text("حالات التشغيل", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            V23StatusRows(
                listOf(
                    "في انتظار التأكيد" to pending,
                    "العميل لا يرد" to noAnswer,
                    "تم التأكيد" to confirmed,
                    "التجهيز والتغليف" to preparing,
                    "جاري الشحن" to shipping,
                    "تم التسليم — تحصيل منتظر" to signed,
                    "تم التحصيل" to collected,
                    "مرتجع" to returned,
                    "ملغي" to cancelled
                )
            )
        }
        item {
            Text("إنشاء سريع", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { onQuickCreate("order") }, modifier = Modifier.weight(1f)) { Text("طلب جديد") }
                FilledTonalButton(onClick = { onQuickCreate("customer") }, modifier = Modifier.weight(1f)) { Text("عميل جديد") }
            }
        }
        if (topProducts.isNotEmpty()) item { V23Breakdown("أكثر المنتجات طلبًا", topProducts.map { it.key to it.value }) }
        if (topGovs.isNotEmpty()) item { V23Breakdown("أعلى المحافظات", topGovs.map { it.key to it.value }) }
        if (sources.isNotEmpty()) item { V23Breakdown("مصادر الطلبات", sources.map { it.key to it.value }) }
        item { Text("أحدث طلبات الفترة", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
        if (orders.isEmpty()) item { V23Empty("لا توجد طلبات في الفترة المختارة") }
        items(orders.take(8), key = { it.id.ifBlank { it.ref + it.phone } }) { order ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(order.name.ifBlank { "عميل" }, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Text(v23Money(order.total), fontWeight = FontWeight.Bold)
                    }
                    Text("#${order.ref} • ${v23StateLabel(order.state)}", style = MaterialTheme.typography.bodySmall)
                    if (order.product.isNotBlank()) Text("${order.product} × ${order.qty}", modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
    }
}

@Composable
private fun V23Kpi(label: String, value: String, modifier: Modifier = Modifier) {
    ElevatedCard(modifier) {
        Column(Modifier.padding(14.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium)
            Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun V23StatusRows(rows: List<Pair<String, Int>>) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            rows.forEach { (label, count) ->
                Row(Modifier.fillMaxWidth()) {
                    Text(label, Modifier.weight(1f))
                    Text(count.toString(), fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun V23Breakdown(title: String, rows: List<Pair<String, Int>>) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, fontWeight = FontWeight.Bold)
            rows.forEachIndexed { index, row ->
                Row(Modifier.fillMaxWidth()) {
                    Text("${index + 1}. ${row.first}", Modifier.weight(1f))
                    Text(row.second.toString(), fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
fun V23CustomerService(snapshot: CommerceSnapshot, onGlobalRefresh: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Instant in-memory hit only on UI thread; encrypted SQLite disk read runs on Dispatchers.IO below.
    var board by remember { mutableStateOf(KunCustomerServiceApi.cachedBoard(context)) }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var stateFilter by remember { mutableStateOf("pending") }
    var filtersExpanded by remember { mutableStateOf(false) }
    var storeFilter by remember { mutableStateOf("") }
    var selectedOrder by remember { mutableStateOf<CsOrderUi?>(null) }
    var quickNoteOrder by remember { mutableStateOf<CsOrderUi?>(null) }
    var quickNoteText by remember { mutableStateOf("") }
    var quickNoteBusy by remember { mutableStateOf(false) }
    var editorTarget by remember { mutableStateOf<Pair<String, CustomerServiceEditorData>?>(null) }
    var editorLoading by remember { mutableStateOf(false) }
    var inFlightOrders by remember { mutableStateOf<Set<String>>(emptySet()) }
    var activeBoardKey by remember { mutableStateOf("") }

    // Switch immediately to matching in-memory cache (or clear stale tab rows), then read disk cache on IO.
    LaunchedEffect(storeFilter, stateFilter) {
        val requestedStore = storeFilter
        val requestedState = stateFilter
        val memoryHit = KunCustomerServiceApi.cachedBoard(context, requestedStore, requestedState)
        board = memoryHit
        if (memoryHit == null) {
            val saved = withContext(Dispatchers.IO) {
                KunCustomerServiceApi.cachedBoardFromDisk(context, requestedStore, requestedState)
            }
            if (board == null && storeFilter == requestedStore && stateFilter == requestedState && saved != null) {
                board = saved
            }
        }
    }

    suspend fun performBoardRefresh(
        keepOrderId: String? = selectedOrder?.id,
        quiet: Boolean = false,
        offset: Int = 0
    ) {
        val requestedStore = storeFilter
        val requestedState = stateFilter
        val requestKey = "$requestedStore|$requestedState"
        if (loading && activeBoardKey == requestKey) return
        activeBoardKey = requestKey
        loading = true
        // A refresh keeps whatever the agent already paged in; "load more" adds one page.
        val pageSize = if (offset == 0)
            (board?.orders?.size ?: 0).coerceIn(KunCustomerServiceApi.CARD_PAGE_SIZE, 200)
        else KunCustomerServiceApi.CARD_PAGE_SIZE
        val netStarted = System.currentTimeMillis()
        val result = try {
            withContext(Dispatchers.IO) {
                KunCustomerServiceApi.fetchBoard(
                    context, requestedStore, requestedState, offset = offset, limit = pageSize
                )
            }
        } finally {
            if (activeBoardKey == requestKey) loading = false
        }
        // A late response from another store/status must never overwrite the selected tab.
        if (activeBoardKey != requestKey || storeFilter != requestedStore || stateFilter != requestedState) return
        if (!quiet || !result.ok) message = result.message
        if (!result.ok) return
        if (offset == 0) {
            CsBoardMetrics.recordNetwork(
                context, System.currentTimeMillis() - netStarted, result.orders.size
            )
        }
        val current = board
        if (offset == 0 || current == null) {
            board = result
        } else {
            val known = current.orders.mapTo(HashSet()) { it.id }
            board = current.copy(
                orders = current.orders + result.orders.filter { it.id !in known },
                total = result.total,
                hasMore = result.hasMore,
                offset = result.offset
            )
        }
        selectedOrder = keepOrderId?.let { id -> board?.orders?.find { it.id == id } }
    }

    fun refreshBoard(keepOrderId: String? = selectedOrder?.id) {
        scope.launch { performBoardRefresh(keepOrderId) }
    }

    // Safety net only: the heavy board (~700 KB for a big queue) is re-read once a minute, and the
    // lightweight live feed below is what makes a new order appear within seconds.
    ForegroundPolling(storeFilter to stateFilter, intervalMillis = 60_000L) {
        performBoardRefresh(quiet = true)
    }

    // Live tail: a few hundred bytes every 8s. A new order is prepended at once, then the full
    // board row replaces it so contact count, payment state and notes arrive too.
    var liveNotice by remember { mutableStateOf("") }
    ForegroundPolling("cs-live-orders", intervalMillis = 8_000L) {
        val fresh = withContext(Dispatchers.IO) { KunCustomerServiceApi.pollNewOrders(context) }
        val current = board
        if (fresh.isEmpty() || current == null) return@ForegroundPolling
        val known = current.orders.mapTo(HashSet()) { it.id }
        val additions = fresh.filter { it.id !in known && (storeFilter.isBlank() || it.storeId == storeFilter) }
        // A new order is pending; on a tab that hides pending orders there is nothing to show.
        if (additions.isEmpty() || stateFilter !in setOf("all", "pending", "contacting")) {
            return@ForegroundPolling
        }
        board = current.copy(orders = additions + current.orders)
        liveNotice = if (additions.size == 1) "وصل أوردر جديد — ظهر في أول القائمة"
        else "وصل ${additions.size} أوردر جديد — ظهروا في أول القائمة"
        delay(1_500)
        performBoardRefresh(keepOrderId = selectedOrder?.id, quiet = true)
    }
    LaunchedEffect(liveNotice) {
        if (liveNotice.isNotBlank()) {
            delay(4_000)
            liveNotice = ""
        }
    }

    val allOrders = board?.orders.orEmpty()
    val filtered = remember(allOrders, query, stateFilter) {
        allOrders.filter { order ->
            val stateOk = when (stateFilter) {
                "all", "contacting" -> true // The server has already applied the contact-claim filter.
                "pending" -> order.state in setOf("pending", "new")
                else -> order.state == stateFilter
            }
            val queryOk = query.isBlank() || listOf(order.name, order.phone, order.ref, order.product, order.gov, order.address, order.storeName, order.awb)
                .any { it.contains(query, true) }
            stateOk && queryOk
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().background(KunColors.Surface)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.weight(1f).height(46.dp),
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                placeholder = { Text("بحث بالعميل أو الهاتف أو الطلب", fontSize = 13.sp) },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium,
                shape = RoundedCornerShape(14.dp)
            )
            IconButton(onClick = { filtersExpanded = !filtersExpanded }, modifier = Modifier.size(40.dp)) {
                Icon(if (filtersExpanded) Icons.Outlined.FilterAltOff else Icons.Outlined.Tune,
                    contentDescription = if (filtersExpanded) "إخفاء الفلاتر" else "عرض الفلاتر",
                    modifier = Modifier.size(20.dp))
            }
            IconButton(onClick = { refreshBoard() }, enabled = !loading, modifier = Modifier.size(40.dp)) {
                Icon(Icons.Outlined.Refresh, contentDescription = "تحديث", modifier = Modifier.size(20.dp))
            }
        }
        if (filtersExpanded) {
            board?.stores?.takeIf { it.isNotEmpty() }?.let { stores ->
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(selected = storeFilter.isBlank(), onClick = { storeFilter = "" },
                        label = { Text("المتجر الحالي") })
                    stores.forEach { store ->
                        FilterChip(selected = storeFilter == store.id, onClick = { storeFilter = store.id },
                            label = { Text(store.name.ifBlank { store.code }) })
                    }
                }
            }
        }
        // Status tabs are ALWAYS visible. The waiting-confirmation queue is the
        // only default queue; other lifecycle stages have dedicated lists.
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            v23CustomerServiceStates().forEach { (key, label) ->
                KunDenseChip(
                    selected = stateFilter == key,
                    onClick = {
                        if (stateFilter != key) {
                            stateFilter = key
                            selectedOrder = null
                        }
                    },
                    label = label,
                    selectedContainer = KunV3.Blue,
                    selectedContent = Color.White
                )
            }
        }
        // Own line, outside the scrolling tabs, so the count is never clipped on a narrow phone.
        Text(
            "معروض ${filtered.size} من ${board?.total ?: filtered.size}" +
                if (stateFilter != "all" || storeFilter.isNotBlank()) " · الفلاتر مفعلة" else "",
            modifier = Modifier.padding(horizontal = 12.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )

        if (!loading && message.isNotBlank() && board?.ok != true) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (message.contains("سجّل الدخول") || message.contains("الجلسة")) message
                    else "تعذر تحديث الطلبات حاليًا.",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = { refreshBoard() }) { Text("إعادة المحاولة") }
            }
        }
        // No standing loading bar: with a cached board on screen the list is already usable, and
        // a progress line that never goes away reads as a screen stuck loading. The only spinner
        // left is the one below, and it appears solely when there is nothing to show yet.
        if (liveNotice.isNotBlank()) {
            Surface(
                color = KunColors.PineSoft,
                shape = KunRadius,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)
            ) {
                Text(
                    liveNotice,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    color = KunColors.Pine, fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.labelMedium
                )
            }
        }
        if (loading && board == null) {
            Box(Modifier.fillMaxWidth().padding(vertical = 18.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            }
        } else if (filtered.isEmpty()) {
            V23Empty(if (board == null) "الطلبات غير متاحة حاليًا" else if (allOrders.isEmpty()) "لا توجد أوردرات خدمة عملاء متاحة" else "لا توجد نتائج مطابقة")
        } else {
            LazyColumn(contentPadding = PaddingValues(start = 12.dp, top = 12.dp, end = 12.dp, bottom = 96.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(filtered, key = { it.id }) { order ->
                    V23CustomerServiceCard(
                        order = order,
                        onOpen = { selectedOrder = order },
                        onNotes = { quickNoteOrder = order; quickNoteText = "" },
                        onEditShipping = { openCustomerServiceJntEditor(context, order.id, order.storeId) },
                        onCall = {
                            if (order.phone.isNotBlank() && order.id !in inFlightOrders) {
                                inFlightOrders = inFlightOrders + order.id
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        KunCustomerServiceApi.claimContact(
                                            context, order.id,
                                            selectedClientId = order.clientId,
                                            selectedStoreId = order.storeId
                                        )
                                    }
                                    inFlightOrders = inFlightOrders - order.id
                                    if (result.ok) {
                                        runCatching {
                                            context.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(order.phone)}")))
                                        }
                                        refreshBoard(order.id)
                                        onGlobalRefresh()
                                    } else {
                                        Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                        },
                        onWhatsApp = {
                            if (order.phone.isNotBlank() && order.id !in inFlightOrders) {
                                inFlightOrders = inFlightOrders + order.id
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        val contact = KunCustomerServiceApi.logContact(
                                            context, order.id, "whatsapp", "contact",
                                            selectedClientId = order.clientId,
                                            selectedStoreId = order.storeId
                                        )
                                        if (contact.ok) KunCustomerServiceApi.logWhatsapp(
                                            context, order.id,
                                            selectedClientId = order.clientId,
                                            selectedStoreId = order.storeId
                                        ) else contact
                                    }
                                    inFlightOrders = inFlightOrders - order.id
                                    if (result.ok) {
                                        val number = v23WhatsappPhone(order.phone)
                                        runCatching {
                                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$number")))
                                        }
                                        refreshBoard(order.id)
                                        onGlobalRefresh()
                                    } else {
                                        Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                        }
                    )
                }
                if (board?.hasMore == true) {
                    item {
                        TextButton(
                            onClick = {
                                scope.launch {
                                    performBoardRefresh(keepOrderId = selectedOrder?.id, offset = allOrders.size)
                                }
                            },
                            enabled = !loading,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                if (loading) "جاري التحميل…"
                                else "تحميل المزيد (${allOrders.size} من ${board?.total ?: allOrders.size})"
                            )
                        }
                    }
                }
            }
        }
    }

    quickNoteOrder?.let { noteOrder ->
        AlertDialog(
            onDismissRequest = { if (!quickNoteBusy) quickNoteOrder = null },
            title = { Text("ملاحظات الطلب") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (noteOrder.latestInternalNote.isNotBlank()) {
                        Text("آخر ملاحظة: ${noteOrder.latestInternalNote}",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedTextField(
                        value = quickNoteText,
                        onValueChange = { quickNoteText = it },
                        label = { Text("ملاحظة داخلية جديدة") },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !quickNoteBusy && quickNoteText.isNotBlank(),
                    onClick = {
                        quickNoteBusy = true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                KunCustomerServiceApi.addNote(
                                    context, noteOrder.id, quickNoteText.trim(),
                                    selectedClientId = noteOrder.clientId,
                                    selectedStoreId = noteOrder.storeId
                                )
                            }
                            quickNoteBusy = false
                            if (result.ok) {
                                quickNoteOrder = null
                                quickNoteText = ""
                                refreshBoard(noteOrder.id)
                                onGlobalRefresh()
                            }
                            Toast.makeText(context, result.message, if (result.ok) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
                        }
                    }
                ) { Text(if (quickNoteBusy) "جاري الحفظ" else "حفظ الملاحظة") }
            },
            dismissButton = { TextButton(
                enabled = !quickNoteBusy, onClick = { quickNoteOrder = null }
            ) { Text("إلغاء") } }
        )
    }

    selectedOrder?.let { order ->
        V23OrderDetailDialog(
            order = order,
            labels = board?.stateLabels.orEmpty(),
            onDismiss = { selectedOrder = null },
            onChanged = {
                refreshBoard(order.id)
                onGlobalRefresh()
            },
            onEditShipping = {
                selectedOrder = null
                openCustomerServiceJntEditor(context, order.id, order.storeId)
            },
            onEdit = {
                if (editorLoading) return@V23OrderDetailDialog
                editorLoading = true
                val targetId = order.id
                scope.launch {
                    val data = withContext(Dispatchers.IO) {
                        KunCustomerServiceApi.fetchEditorData(
                            context, targetId,
                            selectedStoreId = order.storeId,
                            selectedClientId = order.clientId
                        )
                    }
                    editorLoading = false
                    if (data.ok) editorTarget = targetId to data else Toast.makeText(context, data.message, Toast.LENGTH_LONG).show()
                }
            }
        )
    }

    editorTarget?.let { (editingOrderId, data) ->
        V23EditOrderDialog(
            orderId = editingOrderId,
            data = data,
            onDismiss = { editorTarget = null },
            onSaved = {
                editorTarget = null
                refreshBoard(editingOrderId)
                onGlobalRefresh()
            }
        )
    }
}

@Composable
private fun V23CustomerServiceCard(
    order: CsOrderUi,
    onOpen: () -> Unit,
    onNotes: () -> Unit,
    onCall: () -> Unit,
    onWhatsApp: () -> Unit,
    onEditShipping: () -> Unit
) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.elevatedCardElevation(defaultElevation = 2.dp)
    ) {
        Column(
            Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            KunPaymentBadge(order.paymentStatus)
            if (order.returnedFromDeferredToday) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    shape = MaterialTheme.shapes.small
                ) {
                    Text(
                        "رجع من التأجيل اليوم — يحتاج متابعة",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }

            Row(verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        order.name.ifBlank { "عميل بدون اسم" },
                        fontWeight = FontWeight.ExtraBold,
                        style = MaterialTheme.typography.titleMedium
                    )
                    val safeRef = v23VisibleOrderRef(order.ref, order.source)
                    if (safeRef.isNotBlank()) {
                        Text("#$safeRef", color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        v23Money(order.total),
                        fontWeight = FontWeight.ExtraBold,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        shape = MaterialTheme.shapes.small
                    ) {
                        Text(
                            v23StateLabel(order.state),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            if (order.phone.isNotBlank()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Outlined.Call, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                    Text(order.phone, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyLarge)
                }
            }

            if (order.gov.isNotBlank() || order.address.isNotBlank()) {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Outlined.LocationOn, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        listOf(order.gov, order.address).filter { it.isNotBlank() }.joinToString(" — "),
                        modifier = Modifier.weight(1f),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            if (order.product.isNotBlank() || order.productNote.isNotBlank() || order.productLines.length() > 0) {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Outlined.Inbox, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "المنتج • الموديل • اللون / المقاس",
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        v23ProductLines(order.product, order.productNote, order.qty, order.productLines).forEach { line ->
                            Text(
                                line,
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                        Text(
                            "إجمالي القطع: ${order.qty}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            if (order.date.isNotBlank() || order.awb.isNotBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (order.date.isNotBlank()) Text("تاريخ الطلب: ${order.date.take(10)}",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (order.awb.isNotBlank()) Text("البوليصة: ${order.awb}",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (order.customerNote.isNotBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = .6f),
                    shape = MaterialTheme.shapes.small
                ) {
                    Text(
                        "ملاحظة العميل: ${order.customerNote}",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            if (order.storeName.isNotBlank()) {
                Text(
                    order.storeName,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.labelMedium
                )
            }

            if (order.latestInternalNote.isNotBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .55f),
                    shape = MaterialTheme.shapes.small
                ) {
                    Text(
                        "آخر ملاحظة: ${order.latestInternalNote}",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            if (order.groupNotes.length() > 0) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = .5f),
                    shape = MaterialTheme.shapes.small
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("ملاحظات جروب الفريق المرتبطة بالأوردر",
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.labelMedium)
                        for (i in 0 until minOf(order.groupNotes.length(), 3)) {
                            val item = order.groupNotes.optJSONObject(i) ?: continue
                            Text(
                                "${item.optString("byName", "عضو الفريق")}: ${item.optString("note")}",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    shape = MaterialTheme.shapes.small
                ) {
                    Text(
                        "مرات التواصل: ${order.contactCount}",
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.labelMedium
                    )
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onNotes) {
                    Icon(Icons.Outlined.NoteAdd, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(3.dp))
                    Text("ملاحظات")
                }
                TextButton(onClick = onOpen) {
                    Text("التفاصيل والتعديل")
                    Spacer(Modifier.width(4.dp))
                    Icon(Icons.Outlined.Edit, contentDescription = null, modifier = Modifier.size(17.dp))
                }
            }

            val edited = v23LastOrderEdit(order.history)
            if (edited != null) {
                Text(v23OrderEditLabel(edited),
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelSmall)
            }
            if (v23CanEditShipping(order.awb, order.state)) {
                OutlinedButton(onClick = onEditShipping, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Outlined.EditLocationAlt, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("تعديل شحن J&T")
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onCall,
                    enabled = order.phone.isNotBlank(),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Outlined.Call, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("اتصال")
                }
                OutlinedButton(
                    onClick = onWhatsApp,
                    enabled = order.phone.isNotBlank(),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("واتساب")
                }
            }
        }
    }
}
@Composable
private fun V23OrderDetailDialog(
    order: CsOrderUi,
    labels: Map<String, String>,
    onDismiss: () -> Unit,
    onChanged: () -> Unit,
    onEdit: () -> Unit,
    onEditShipping: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var actionBusy by remember { mutableStateOf(false) }
    var selectedState by remember(order.id, order.state) { mutableStateOf(order.state) }
    var deferUntil by remember(order.id, order.deferUntil) { mutableStateOf(order.deferUntil) }
    var awb by remember(order.id, order.awb) { mutableStateOf(order.awb) }
    var note by remember(order.id) { mutableStateOf("") }
    var cancelReason by remember(order.id) { mutableStateOf("") }
    var returnType by remember(order.id) { mutableStateOf("full") }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmShip by remember(order.id) { mutableStateOf(false) }
    var enrichedProducts by remember(order.id) { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(order.id) {
        // Preserve the instant board summary while line items are fetched in background.
        val result = withContext(Dispatchers.IO) {
            KunCustomerServiceApi.fetchOrderDetails(context, order.id,
                selectedClientId = order.clientId, selectedStoreId = order.storeId)
        }
        if (result.ok) {
            enrichedProducts = v23EnrichedProductLines(result.data.optJSONArray("items") ?: JSONArray())
        }
    }

    fun runAction(block: suspend () -> CustomerServiceJsonResult, after: (() -> Unit)? = null, afterResult: ((CustomerServiceJsonResult) -> Unit)? = null) {
        if (actionBusy) return
        actionBusy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { block() }
            actionBusy = false
            Toast.makeText(context, result.message, if (result.ok) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
            if (result.ok) {
                after?.invoke()
                afterResult?.invoke(result)
                onChanged()
            }
        }
    }

    if (confirmShip) {
        AlertDialog(
            onDismissRequest = { confirmShip = false },
            title = { Text("إرسال الأوردر إلى J&T") },
            text = { Text("سيتم إنشاء شحنة حقيقية وإصدار بوليصة رسمية. سينتقل الأوردر إلى جاري الشحن فقط عند نجاح J&T. هل تريد المتابعة؟") },
            confirmButton = {
                TextButton(onClick = {
                    confirmShip = false
                    runAction(
                        { KunCustomerServiceApi.shipOrder(context, order.id, order.storeId) },
                        afterResult = { shipped ->
                            val url = shipped.data.optString("url")
                            if (url.startsWith("https://")) {
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                            }
                        }
                    )
                }) { Text("إرسال وطباعة") }
            },
            dismissButton = { TextButton(onClick = { confirmShip = false }) { Text("إلغاء") } }
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(v23VisibleOrderRef(order.ref, order.source).takeIf { it.isNotBlank() }?.let { "الأوردر #$it" } ?: "تفاصيل أوردر ${order.name}") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 620.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                KunPaymentBadge(order.paymentStatus)
                V23DetailRow("العميل", order.name)
                V23DetailRow("الهاتف", order.phone)
                V23DetailRow("المتجر", order.storeName)
                V23DetailRow("المحافظة", order.gov)
                V23DetailRow("العنوان", order.address)
                V23DetailRow("المنتجات والموديل واللون", (enrichedProducts.takeIf { it.isNotEmpty() }
                    ?: v23ProductLines(order.product, order.productNote, order.qty, order.productLines)).joinToString("\n"))
                if (order.productNote.isNotBlank()) V23DetailRow("اختيار/لون/مقاس", order.productNote)
                V23DetailRow("الكمية", order.qty.toString())
                V23DetailRow("سعر الوحدة", v23Money(order.unitPrice))
                V23DetailRow("الإجمالي", v23Money(order.total))
                V23DetailRow("المصدر", order.source)
                V23DetailRow("التاريخ", order.date)
                v23LastOrderEdit(order.history)?.let { V23DetailRow("آخر تعديل", v23OrderEditLabel(it)) }
                V23DetailRow("الحالة", labels[order.state] ?: v23StateLabel(order.state))
                V23DetailRow("مرات التواصل المسجلة", order.contactCount.toString())
                if (order.customerNote.isNotBlank()) V23DetailRow("ملاحظة العميل", order.customerNote)
                if (order.latestInternalNote.isNotBlank()) V23DetailRow("آخر ملاحظة داخلية", order.latestInternalNote)
                if (order.stockBatchName.isNotBlank()) V23DetailRow("دفعة المخزون", order.stockBatchName)
                if (order.stockAllocationStatus.isNotBlank()) V23DetailRow("حالة تخصيص المخزون", order.stockAllocationStatus)

                HorizontalDivider()
                Text("تغيير الحالة", fontWeight = FontWeight.Bold)
                val isTerminalLocked = order.state in setOf("collected", "cancelled")
                val isPostShipping = order.state in setOf("shipped", "signed", "collected", "returned")
                if (isTerminalLocked) {
                    Text(
                        "هذا الطلب في حالة نهائية (${labels[order.state] ?: v23StateLabel(order.state)}) ولا يمكن تغيير حالته مباشرة.",
                        style = MaterialTheme.typography.bodySmall,
                        color = KunColors.Ink2
                    )
                } else {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        v23AllStates()
                            .filterNot { it.first == "cancelled" && isPostShipping }
                            .forEach { state ->
                                FilterChip(selected = selectedState == state.first, onClick = { selectedState = state.first }, label = { Text(labels[state.first] ?: state.second) })
                            }
                    }
                    if (selectedState == "deferred") {
                        OutlinedTextField(value = deferUntil, onValueChange = { deferUntil = it }, label = { Text("تاريخ التأجيل YYYY-MM-DD") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                    }
                    if (selectedState == "cancelled" || selectedState == "returned") {
                        if (selectedState == "returned") {
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf("full" to "مرتجع كامل", "partial" to "مرتجع جزئي", "exchange" to "استبدال").forEach { (id, label) ->
                                    FilterChip(selected = returnType == id, onClick = { returnType = id }, label = { Text(label) })
                                }
                            }
                        }
                        OutlinedTextField(
                            value = cancelReason,
                            onValueChange = { cancelReason = it },
                            label = { Text(if (selectedState == "returned") "سبب المرتجع (إجباري — حرفان على الأقل)" else "سبب الإلغاء (إجباري — حرفان على الأقل)") },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 2
                        )
                    }
                    Button(
                        onClick = {
                            if (selectedState == "shipped") confirmShip = true
                            else runAction({
                                KunCustomerServiceApi.updateState(
                                    context, order.id, selectedState, deferUntil, order.stockBatchId, cancelReason,
                                    selectedClientId = order.clientId,
                                    returnType = returnType,
                                    selectedStoreId = order.storeId
                                )
                            })
                        },
                        enabled = !actionBusy && selectedState.isNotBlank() && selectedState != order.state &&
                            (selectedState != "deferred" || deferUntil.matches(Regex("^\\d{4}-\\d{2}-\\d{2}$"))) &&
                            ((selectedState != "cancelled" && selectedState != "returned") || cancelReason.trim().length >= 2) &&
                            (selectedState != "shipped" || order.state in setOf("confirmed", "preparing")),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("حفظ الحالة") }
                }

                HorizontalDivider()
                Text("البوليصة AWB", fontWeight = FontWeight.Bold)
                OutlinedTextField(value = awb, onValueChange = { awb = it }, label = { Text("رقم البوليصة") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedButton(
                    onClick = {
                        runAction({
                            KunCustomerServiceApi.saveAwb(
                                context, order.id, awb,
                                selectedClientId = order.clientId,
                                selectedStoreId = order.storeId
                            )
                        })
                    },
                    enabled = !actionBusy,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("حفظ AWB") }

                HorizontalDivider()
                Text("التواصل والملاحظات", fontWeight = FontWeight.Bold)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (order.phone.isNotBlank()) {
                        OutlinedButton(
                            onClick = {
                                runAction(
                                    {
                                        KunCustomerServiceApi.claimContact(
                                            context, order.id,
                                            selectedClientId = order.clientId,
                                            selectedStoreId = order.storeId
                                        )
                                    },
                                    after = {
                                        runCatching {
                                            context.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(order.phone)}")))
                                        }
                                    }
                                )
                            },
                            modifier = Modifier.weight(1f), enabled = !actionBusy
                        ) { Icon(Icons.Outlined.Call, null); Spacer(Modifier.width(4.dp)); Text("مكالمة") }
                    }
                    OutlinedButton(
                        onClick = {
                            runAction({
                                KunCustomerServiceApi.logContact(
                                    context, order.id, "phone", "contact",
                                    selectedClientId = order.clientId,
                                    selectedStoreId = order.storeId
                                )
                            })
                        },
                        modifier = Modifier.weight(1f), enabled = !actionBusy
                    ) { Text("تواصل") }
                }
                if (order.phone.isNotBlank()) {
                    FilledTonalButton(
                        onClick = {
                            if (actionBusy) return@FilledTonalButton
                            actionBusy = true
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    val contact = KunCustomerServiceApi.logContact(
                                        context, order.id, "whatsapp", "contact",
                                        selectedClientId = order.clientId,
                                        selectedStoreId = order.storeId
                                    )
                                    if (contact.ok) KunCustomerServiceApi.logWhatsapp(
                                        context, order.id,
                                        selectedClientId = order.clientId,
                                        selectedStoreId = order.storeId
                                    ) else contact
                                }
                                actionBusy = false
                                if (result.ok) {
                                    val number = v23WhatsappPhone(order.phone)
                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$number"))) }
                                    onChanged()
                                } else Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(), enabled = !actionBusy
                    ) { Text("واتساب") }
                }
                OutlinedTextField(value = note, onValueChange = { note = it }, label = { Text("ملاحظة داخلية") }, modifier = Modifier.fillMaxWidth(), minLines = 2)
                Button(
                    onClick = {
                        runAction(
                            {
                                KunCustomerServiceApi.addNote(
                                    context, order.id, note,
                                    selectedClientId = order.clientId,
                                    selectedStoreId = order.storeId
                                )
                            },
                            after = { note = "" }
                        )
                    },
                    enabled = !actionBusy && note.isNotBlank(), modifier = Modifier.fillMaxWidth()
                ) { Text("إضافة الملاحظة") }

                HorizontalDivider()
                if (v23CanEditShipping(order.awb, order.state)) {
                    OutlinedButton(onClick = onEditShipping, modifier = Modifier.fillMaxWidth(), enabled = !actionBusy) {
                        Icon(Icons.Outlined.EditLocationAlt, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("تعديل شحن J&T")
                    }
                }
                Button(onClick = onEdit, modifier = Modifier.fillMaxWidth(), enabled = !actionBusy) {
                    Icon(Icons.Outlined.Edit, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("تعديل بيانات الأوردر والمنتجات")
                }

                HorizontalDivider()
                Text("سجل المكالمات المرصودة", fontWeight = FontWeight.Bold)
                val calls = buildList {
                    for (i in 0 until order.contactLog.length()) {
                        val event = order.contactLog.optJSONObject(i) ?: continue
                        if (event.optString("channel") == "phone" && event.optString("intent") == "screened") add(event)
                    }
                }
                Text("عدد محاولات الاتصال التي رصدها Android: ${calls.size}", style = MaterialTheme.typography.bodySmall)
                if (calls.isEmpty()) Text("لا توجد مكالمات مسجلة من خدمة Caller ID", style = MaterialTheme.typography.bodySmall)
                calls.asReversed().forEach { event -> V23HistoryEvent(event) }
                Text("سجل الأوردر", fontWeight = FontWeight.Bold)
                if (order.history.length() == 0) Text("لا يوجد سجل بعد", style = MaterialTheme.typography.bodySmall)
                for (i in order.history.length() - 1 downTo 0) {
                    val event = order.history.optJSONObject(i) ?: continue
                    V23HistoryEvent(event)
                }

                TextButton(onClick = { confirmDelete = true }, enabled = !actionBusy, modifier = Modifier.fillMaxWidth()) {
                    Text("حذف الأوردر", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("إغلاق") } }
    )

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("تأكيد حذف الأوردر") },
            text = { Text("الحذف نهائي ويخضع لنفس صلاحيات الويب. هل تريد حذف طلب ${order.name}؟") },
            confirmButton = {
                Button(
                    onClick = {
                        confirmDelete = false
                        runAction({ KunCustomerServiceApi.deleteOrder(context, order.id) }, after = onDismiss)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) { Text("حذف نهائي") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("إلغاء") } }
        )
    }
}

@Composable
private fun V23HistoryEvent(event: JSONObject) {
    val type = event.optString("type")
    val state = event.optString("state")
    val note = event.optString("note")
    val by = event.optString("byName").ifBlank { event.optString("by") }
    val at = event.optString("at")
    val time = runCatching {
        Instant.parse(at).atZone(ZoneId.of("Africa/Cairo"))
            .format(DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss"))
    }.getOrDefault(at)
    val changes = buildList {
        val before = event.optJSONObject("before")
        val after = event.optJSONObject("after")
        if (before != null && after != null) {
            listOf(
                "name" to "الاسم", "phone" to "الهاتف", "gov" to "المحافظة",
                "address" to "العنوان", "total" to "الإجمالي",
                "product" to "المنتج", "qty" to "الكمية"
            ).forEach { (key, label) ->
                val previous = before.optString(key)
                val current = after.optString(key)
                if (previous != current) add("$label: $previous ← $current")
            }
        }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(10.dp)) {
            Text(
                when {
                    note.isNotBlank() -> note
                    state.isNotBlank() -> v23StateLabel(state)
                    type == "contact" && event.optString("intent") == "screened" ->
                        "مكالمة رصدها الهاتف" + when(event.optString("direction")) {
                            "incoming" -> " (واردة)"
                            "outgoing" -> " (صادرة)"
                            else -> ""
                        }
                    type.isNotBlank() -> v23EventLabel(type)
                    else -> "إجراء"
                },
                fontWeight = FontWeight.Bold
            )
            Text(listOf(by, time).filter { it.isNotBlank() }.joinToString(" • "), style = MaterialTheme.typography.bodySmall)
            event.optString("previousState").takeIf { it.isNotBlank() }?.let {
                Text("الحالة قبل التغيير: ${v23StateLabel(it)}", style = MaterialTheme.typography.bodySmall)
            }
            changes.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun V23DetailRow(label: String, value: String) {
    if (value.isBlank()) return
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        Text(value)
    }
}

data class CsCatalogVariant(val id: String, val name: String, val sku: String, val price: Double?)
data class CsCatalogProduct(val id: String, val name: String, val sku: String, val price: Double, val variants: List<CsCatalogVariant>)
data class CsEditItem(
    val productId: String,
    val variantId: String,
    val productName: String,
    val variantLabel: String,
    val sku: String,
    val qty: Int,
    val unitPrice: Double
)

@Composable
private fun V23EditOrderDialog(
    orderId: String,
    data: CustomerServiceEditorData,
    onDismiss: () -> Unit,
    onSaved: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val details = data.details
    val order = remember(data) { details.optJSONObject("order") ?: JSONObject() }
    val customer = remember(data) { details.optJSONObject("customer") ?: JSONObject() }
    val address = remember(data) { details.optJSONObject("address") ?: JSONObject() }
    val catalog = remember(data) { v23ParseCatalog(data.catalog) }
    val items = remember(data) { mutableStateListOf<CsEditItem>().apply { addAll(v23InitialEditItems(details)) } }
    var name by remember(data) { mutableStateOf(customer.optString("name")) }
    var phone by remember(data) { mutableStateOf(customer.optString("phone")) }
    var gov by remember(data) { mutableStateOf(address.optString("government").ifBlank { customer.optString("government") }) }
    var deliveryAddress by remember(data) { mutableStateOf(address.optString("address").ifBlank { customer.optString("address") }) }
    var couponCode by remember(data) { mutableStateOf(order.optString("couponCode")) }
    var customerNote by remember(data) { mutableStateOf(order.optString("customerNote")) }
    var totalText by remember(data) { mutableStateOf((details.optJSONObject("summary")?.optDouble("total", 0.0) ?: 0.0).toString()) }
    var busy by remember { mutableStateOf(false) }

    fun recalc() {
        totalText = items.sumOf { it.qty.coerceAtLeast(1) * it.unitPrice.coerceAtLeast(0.0) }.toString()
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("تعديل الأوردر") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 650.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("بيانات العميل والتوصيل", fontWeight = FontWeight.Bold)
                V23TextField(name, { name = it }, "اسم العميل")
                V23TextField(phone, { phone = it }, "رقم الهاتف", KeyboardType.Phone)
                V23TextField(gov, { gov = it }, "المحافظة")
                V23TextField(deliveryAddress, { deliveryAddress = it }, "العنوان")

                HorizontalDivider()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("منتجات الطلب", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TextButton(onClick = { items.add(CsEditItem("", "", "", "", "", 1, 0.0)) }) { Text("+ إضافة منتج") }
                }
                items.forEachIndexed { index, item ->
                    V23EditItemCard(
                        item = item,
                        catalog = catalog,
                        canRemove = items.size > 1,
                        onChange = { updated -> items[index] = updated; recalc() },
                        onRemove = { if (items.size > 1) { items.removeAt(index); recalc() } }
                    )
                }

                HorizontalDivider()
                V23TextField(couponCode, { couponCode = it }, "كود الخصم")
                V23TextField(totalText, { totalText = it }, "إجمالي الطلب", KeyboardType.Decimal)
                OutlinedTextField(value = customerNote, onValueChange = { customerNote = it }, label = { Text("ملاحظة العميل على الطلب") }, modifier = Modifier.fillMaxWidth(), minLines = 2)
                Text("كل تعديل يُسجل في سجل الأوردر بنفس آلية الويب.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (busy) return@Button
                    if (name.isBlank() || phone.isBlank() || items.any { it.productName.isBlank() }) {
                        Toast.makeText(context, "الاسم والهاتف واسم كل منتج مطلوبة", Toast.LENGTH_LONG).show()
                        return@Button
                    }
                    busy = true
                    val payload = JSONObject()
                        .put("name", name.trim())
                        .put("phone", phone.trim())
                        .put("gov", gov.trim())
                        .put("address", deliveryAddress.trim())
                        .put("couponCode", couponCode.trim())
                        .put("customerNote", customerNote.trim())
                        .put("total", totalText.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0)
                        .put("items", JSONArray().apply {
                            items.forEach { item ->
                                put(JSONObject()
                                    .put("productId", item.productId)
                                    .put("variantId", item.variantId)
                                    .put("productName", item.productName.trim())
                                    .put("variantLabel", item.variantLabel.trim())
                                    .put("sku", item.sku)
                                    .put("qty", item.qty.coerceAtLeast(1))
                                    .put("unitPrice", item.unitPrice.coerceAtLeast(0.0)))
                            }
                        })
                    scope.launch {
                        val result = withContext(Dispatchers.IO) { KunCustomerServiceApi.editOrder(context, orderId, payload) }
                        busy = false
                        Toast.makeText(context, result.message, if (result.ok) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
                        if (result.ok) onSaved()
                    }
                },
                enabled = !busy
            ) { Text(if (busy) "جارٍ الحفظ..." else "حفظ التعديلات") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("إلغاء") } }
    )
}

@Composable
private fun V23EditItemCard(
    item: CsEditItem,
    catalog: List<CsCatalogProduct>,
    canRemove: Boolean,
    onChange: (CsEditItem) -> Unit,
    onRemove: () -> Unit
) {
    var productMenu by remember { mutableStateOf(false) }
    var variantMenu by remember { mutableStateOf(false) }
    val selectedProduct = catalog.find { it.id == item.productId }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box {
                OutlinedButton(onClick = { productMenu = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(selectedProduct?.name ?: if (item.productName.isBlank()) "اختر منتج أو اكتب يدويًا" else item.productName)
                }
                DropdownMenu(expanded = productMenu, onDismissRequest = { productMenu = false }) {
                    DropdownMenuItem(text = { Text("منتج يدوي") }, onClick = {
                        productMenu = false
                        onChange(item.copy(productId = "", variantId = "", variantLabel = "", sku = ""))
                    })
                    catalog.forEach { product ->
                        DropdownMenuItem(text = { Text(product.name) }, onClick = {
                            productMenu = false
                            onChange(item.copy(productId = product.id, variantId = "", productName = product.name, variantLabel = "", sku = product.sku, unitPrice = product.price))
                        })
                    }
                }
            }
            if (selectedProduct?.variants?.isNotEmpty() == true) {
                Box {
                    OutlinedButton(onClick = { variantMenu = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(item.variantLabel.ifBlank { "اختر اللون / المقاس / الاختيار" })
                    }
                    DropdownMenu(expanded = variantMenu, onDismissRequest = { variantMenu = false }) {
                        DropdownMenuItem(text = { Text("بدون اختيار") }, onClick = {
                            variantMenu = false
                            onChange(item.copy(variantId = "", variantLabel = "", sku = selectedProduct.sku))
                        })
                        selectedProduct.variants.forEach { variant ->
                            DropdownMenuItem(text = { Text(variant.name) }, onClick = {
                                variantMenu = false
                                onChange(item.copy(variantId = variant.id, variantLabel = variant.name, sku = variant.sku.ifBlank { selectedProduct.sku }, unitPrice = variant.price ?: selectedProduct.price))
                            })
                        }
                    }
                }
            }
            V23TextField(item.productName, { onChange(item.copy(productName = it)) }, "اسم المنتج / وصف يدوي")
            if (item.variantLabel.isNotBlank() || item.productId.isBlank()) {
                V23TextField(item.variantLabel, { onChange(item.copy(variantLabel = it)) }, "اللون / المقاس / الاختيار")
            }
            var qtyText by remember(item.productId, item.variantId) { mutableStateOf(item.qty.toString()) }
            var priceText by remember(item.productId, item.variantId, item.unitPrice) {
                mutableStateOf(if (item.unitPrice % 1.0 == 0.0) item.unitPrice.toLong().toString() else item.unitPrice.toString())
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = qtyText,
                    onValueChange = { raw ->
                        val digits = raw.filter { it.isDigit() }
                        qtyText = digits
                        digits.toIntOrNull()?.takeIf { it >= 1 }?.let { parsed ->
                            if (parsed != item.qty) onChange(item.copy(qty = parsed))
                        }
                    },
                    label = { Text("الكمية") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f), singleLine = true
                )
                OutlinedTextField(
                    value = priceText,
                    onValueChange = { raw ->
                        val clean = buildString {
                            var dot = false
                            for (ch in raw) {
                                if (ch.isDigit()) append(ch)
                                else if (ch == '.' && !dot) { append(ch); dot = true }
                            }
                        }
                        priceText = clean
                        clean.toDoubleOrNull()?.takeIf { it >= 0.0 }?.let { parsed ->
                            if (parsed != item.unitPrice) onChange(item.copy(unitPrice = parsed))
                        }
                    },
                    label = { Text("سعر الوحدة") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f), singleLine = true
                )
            }
            if (canRemove) TextButton(onClick = onRemove, modifier = Modifier.align(Alignment.End)) { Text("حذف البند", color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun V23TextField(value: String, onValue: (String) -> Unit, label: String, keyboard: KeyboardType = KeyboardType.Text) {
    OutlinedTextField(
        value = value,
        onValueChange = onValue,
        label = { Text(label) },
        modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        singleLine = true
    )
}

@Composable
private fun V23Empty(text: String) {
    Column(Modifier.fillMaxWidth().padding(30.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Outlined.Inbox, contentDescription = null, modifier = Modifier.size(44.dp))
        Text(text, modifier = Modifier.padding(top = 8.dp))
    }
}

private fun v23InitialEditItems(details: JSONObject): List<CsEditItem> {
    val array = details.optJSONArray("items") ?: JSONArray()
    val list = buildList {
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            add(
                CsEditItem(
                    productId = item.optString("productId"),
                    variantId = item.optString("variantId"),
                    productName = item.optString("name").ifBlank { item.optString("productName") },
                    variantLabel = item.optString("variantName").ifBlank { item.optString("note") }.ifBlank { item.optString("variantLabel") },
                    sku = item.optString("variantSku").ifBlank { item.optString("sku") },
                    qty = item.optInt("quantity", item.optInt("qty", 1)).coerceAtLeast(1),
                    unitPrice = item.optDouble("price", item.optDouble("unitPrice", 0.0)).coerceAtLeast(0.0)
                )
            )
        }
    }
    return if (list.isEmpty()) listOf(CsEditItem("", "", "", "", "", 1, 0.0)) else list
}

private fun v23ParseCatalog(array: JSONArray): List<CsCatalogProduct> = buildList {
    for (i in 0 until array.length()) {
        val product = array.optJSONObject(i) ?: continue
        val variants = buildList {
            val v = product.optJSONArray("variants") ?: JSONArray()
            for (j in 0 until v.length()) {
                val variant = v.optJSONObject(j) ?: continue
                if (variant.has("active") && !variant.optBoolean("active", true)) continue
                val rawPrice = variant.opt("price")
                val price = if (rawPrice == null || rawPrice == JSONObject.NULL) null else rawPrice.toString().toDoubleOrNull()
                add(CsCatalogVariant(variant.optString("id"), variant.optString("name"), variant.optString("sku"), price))
            }
        }
        add(CsCatalogProduct(product.optString("id"), product.optString("name"), product.optString("sku"), product.optDouble("price", 0.0), variants))
    }
}

private fun v23CustomerServiceStates(): List<Pair<String, String>> = listOf(
    "pending" to "في انتظار التأكيد",
    "contacting" to "جاري التواصل",
    "no_answer" to "لا يرد",
    "confirmed" to "تم التأكيد",
    "preparing" to "التجهيز",
    "shipped" to "جاري الشحن",
    "signed" to "تم التسليم",
    "collected" to "تم التحصيل",
    "deferred" to "مؤجل",
    "cancelled" to "العميل لغى",
    "returned" to "مرتجع",
    "all" to "كل الحالات"
)

private fun v23AllStates(): List<Pair<String, String>> = listOf(
    "pending" to "في انتظار التأكيد",
    "no_answer" to "العميل لا يرد",
    "confirmed" to "تم التأكيد",
    "preparing" to "التجهيز والتغليف",
    "shipped" to "جاري الشحن",
    "signed" to "تم التسليم — تحصيل منتظر",
    "collected" to "تم التحصيل",
    "returned" to "مرتجع",
    "cancelled" to "تم إلغاء الطلب",
    "deferred" to "مؤجل"
)

private fun v23StateLabel(state: String): String = v23AllStates().firstOrNull { it.first == state }?.second ?: when (state) {
    "new" -> "جديد"
    "shipping", "in_shipping" -> "جاري الشحن"
    else -> state.ifBlank { "بدون حالة" }
}

private fun v23EventLabel(type: String): String = when (type) {
    "internal_note" -> "ملاحظة داخلية"
    "contact" -> "تواصل مع العميل"
    "awb" -> "تحديث البوليصة"
    "order_edit" -> "تعديل الأوردر"
    "defer_return" -> "رجوع من التأجيل"
    "whatsapp" -> "واتساب"
    else -> type.replace('_', ' ')
}

private fun v23WhatsappPhone(raw: String): String {
    var digits = raw.filter(Char::isDigit)
    if (digits.startsWith("00")) digits = digits.drop(2)
    return when {
        digits.matches(Regex("^01\\d{9}$")) -> "20" + digits.drop(1)
        digits.matches(Regex("^05\\d{8}$")) -> "966" + digits.drop(1)
        else -> digits
    }
}

private fun v23Money(value: Double): String = NumberFormat.getNumberInstance(Locale("ar", "EG")).format(value) + " ج.م"
private fun v23Percent(value: Double): String = String.format(Locale.US, "%.1f%%", value)
