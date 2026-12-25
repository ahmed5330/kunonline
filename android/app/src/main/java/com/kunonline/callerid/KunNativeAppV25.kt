package com.kunonline.callerid

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.time.Instant
import java.util.Locale

/**
 * Prevent redundant silent requests while respecting the active tab's cadence.
 * A foreground operational tab should never inherit the home screen's 60s delay.
 */
internal fun v25SkipSilentRefresh(silent: Boolean, hasSnapshot: Boolean, nowMs: Long,
                                  previousSuccessMs: Long, minIntervalMs: Long): Boolean =
    silent && hasSnapshot && previousSuccessMs > 0 &&
        nowMs >= previousSuccessMs && nowMs - previousSuccessMs < minIntervalMs.coerceAtLeast(0L)

private const val V25_FOREGROUND_SYNC_MS = 60_000L
private const val V25_OPERATIONAL_SYNC_MS = 15_000L
private const val V25_CONTACT_REFRESH_MS = 15_000L
private const val V25_CONTACT_WINDOW_MS = 5L * 60L * 1000L
private const val V25_ORDERS_CALLER_SYNC_MS = 30_000L
private const val V25_HOME_SUMMARY_MS = 20_000L

private enum class MobileV25Tab(val label: String) {
    HOME("الرئيسية"),
    ORDERS("الطلبات"),
    CUSTOMER_SERVICE("خدمة العملاء"),
    SETTINGS("الإعدادات")
}

private enum class V25OrderFilter(val label: String, val states: Set<String>, val serverTab: String = "all") {
    ALL("الكل", emptySet(), "all"),
    PENDING("انتظار التأكيد", setOf("pending", "new"), "pending"),
    CONTACT("لا يرد", setOf("no_answer"), "no_answer"),
    CONFIRMED("تم التأكيد", setOf("confirmed", "preparing"), "all"),
    SHIPPING("الشحن", setOf("shipping", "in_shipping", "shipped", "signed"), "all"),
    COLLECTED("تم التحصيل", setOf("collected"), "delivered"),
    CLOSED("ملغي / مرتجع", setOf("cancelled", "returned"), "all")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KunNativeAppV25(
    activity: MainActivity,
    onOpenCollaboration: () -> Unit = {},
    onOpenSystemSections: () -> Unit = {},
    homeRequest: Int = 0,
    settingsRequest: Int = 0
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sessionActive by KunApi.sessionActive.collectAsState()
    var loggedIn by remember { mutableStateOf(KunApi.hasSession(context)) }
    var snapshot by remember { mutableStateOf(KunApi.cachedSnapshot(context)) }
    var loading by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var lastRefreshElapsed by remember { mutableLongStateOf(0L) }
    var message by remember { mutableStateOf("") }
    var syncError by remember { mutableStateOf("") }
    var syncNotice by remember { mutableStateOf("") }
    var consecutiveFailures by remember { mutableIntStateOf(0) }
    // Home headline numbers come from the small server aggregate, not the full snapshot.
    var summary by remember { mutableStateOf<MobileSummary?>(null) }
    var summaryUnsupported by remember { mutableStateOf(false) }
    var summaryBusy by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(MobileV25Tab.HOME) }
    var showGlobalSearch by remember { mutableStateOf(false) }
    var newOrdersNotice by remember { mutableStateOf("") }
    var lastSyncAt by remember { mutableLongStateOf(CustomerCache.lastSyncedAt(context)) }
    val cachedStores = remember { KunApi.cachedStoreOptions(context) }
    var storeOptions by remember { mutableStateOf(cachedStores?.stores.orEmpty()) }
    var currentStore by remember { mutableStateOf(cachedStores?.current ?: ScopeInfo()) }
    var storeOptionsLoading by remember { mutableStateOf(false) }
    var storeOptionsError by remember { mutableStateOf("") }
    var storeAccessDiagnostic by remember { mutableStateOf("") }
    var displayName by remember { mutableStateOf("") }
    val dateRevision = MobileDateFilterState.revision

    LaunchedEffect(sessionActive) {
        if (!sessionActive && loggedIn) {
            loggedIn = false
            snapshot = null
            summary = null
            storeOptions = emptyList()
            currentStore = ScopeInfo()
            displayName = ""
            selected = MobileV25Tab.HOME
        }
    }

    LaunchedEffect(homeRequest) {
        if (homeRequest > 0) selected = MobileV25Tab.HOME
    }

    // One settings screen, reachable from the header gear and from the sections list.
    LaunchedEffect(settingsRequest) {
        if (settingsRequest > 0) selected = MobileV25Tab.SETTINGS
    }

    fun rawOrderIds(value: CommerceSnapshot?): Set<String> {
        val array = value?.raw?.optJSONArray("orders") ?: return emptySet()
        return buildSet {
            for (index in 0 until array.length()) {
                val id = array.optJSONObject(index)?.optString("id").orEmpty()
                if (id.isNotBlank()) add(id)
            }
        }
    }

    suspend fun performRefresh(manual: Boolean = false, silent: Boolean = false, minIntervalMs: Long = V25_FOREGROUND_SYNC_MS) {
        if (!loggedIn || refreshing) return
        // A foreground resume or tab change must not request the whole order
        // snapshot again while a recent successful refresh is still fresh.
        val now = SystemClock.elapsedRealtime()
        if (v25SkipSilentRefresh(silent, snapshot != null, now, lastRefreshElapsed, minIntervalMs)) return
        refreshing = true
        syncNotice = ""
        if (!silent) loading = true
        val previous = snapshot
        val hadSnapshot = previous != null
        val previousIds = if (hadSnapshot && !silent) rawOrderIds(previous) else emptySet()
        val result = try {
            // Manual refresh also uses the authoritative delta endpoint. Clearing its baseline
            // on every tap previously re-downloaded every order unnecessarily.
            withContext(Dispatchers.IO) { KunApi.fetchState(context, forceFull = false) }
        } finally {
            refreshing = false
            if (!silent) loading = false
        }
        lastRefreshElapsed = if (result.ok) SystemClock.elapsedRealtime() else 0L
        if (result.ok) {
            syncError = ""
            consecutiveFailures = 0
            lastSyncAt = CustomerCache.lastSyncedAt(context)
            // No JSON changes: do not replace Compose state, parse the order
            // list again or show loading on the screen.
            if (!result.changed && hadSnapshot) {
                if (manual) message = result.message
                return
            }
            val next = result.snapshot ?: CommerceSnapshot()
            snapshot = next
            val nextIds = if (hadSnapshot && !silent) rawOrderIds(next) else emptySet()
            val added = if (hadSnapshot && !silent) nextIds.count { it !in previousIds } else 0
            newOrdersNotice = when {
                added > 0 -> if (added == 1) "وصل أوردر جديد وتمت مزامنته مع المكالمات" else "وصل $added أوردر جديد وتمت مزامنته مع المكالمات"
                manual -> "تم تحديث الطلبات وCaller ID"
                else -> ""
            }
            if (manual) message = result.message
        } else {
            if (result.accessDenied) {
                // Store permission was revoked: never keep displaying stale data.
                snapshot = null
            }
            consecutiveFailures += 1
            // One dropped poll on a weak mobile connection is not news: keep the saved
            // data on screen and retry quietly instead of showing a red failure.
            if (consecutiveFailures >= 2 || !hadSnapshot || result.accessDenied) {
                syncError = result.message
                syncNotice = ""
            } else {
                syncNotice = "تعذر التحديث الآن — البيانات المعروضة محفوظة، وسيُعاد المحاولة تلقائيًا"
            }
            if (manual || !hadSnapshot || result.accessDenied) message = result.message
            if (!KunApi.hasSession(context)) {
                snapshot = null
                loggedIn = false
            }
        }
    }

    suspend fun loadSummary() {
        if (!loggedIn || summaryBusy) return
        summaryBusy = true
        val range = MobileDateFilterState.bounds()
        val (from, to) = ordersPageRange(range.start, range.end)
        val result = withContext(Dispatchers.IO) { KunMobileSummaryApi.fetch(context, from = from, to = to) }
        summaryBusy = false
        if (result.unsupported) {
            // Older server: keep the snapshot-based home screen instead of an empty one.
            summaryUnsupported = true
            summary = null
            return
        }
        if (result.ok) {
            summaryUnsupported = false
            summary = result
        }
    }

    fun refresh(manual: Boolean = false) {
        if (!loggedIn || loading) return
        scope.launch { performRefresh(manual) }
    }

    // Read the last encrypted server snapshot in the background, without
    // blocking first frame. A live result or store switch always wins.
    LaunchedEffect(loggedIn, currentStore) {
        if (loggedIn && snapshot == null) {
            val saved = withContext(Dispatchers.IO) { KunApi.cachedSnapshotFromDisk(context) }
            if (loggedIn && snapshot == null && saved != null) {
                snapshot = saved
                syncNotice = "تُعرض بيانات محفوظة على الهاتف إلى أن يكتمل التحديث"
            }
        }
    }

    LaunchedEffect(loggedIn) {
        if (!loggedIn) {
            storeOptions = emptyList()
            currentStore = ScopeInfo()
            storeOptionsError = ""
            storeAccessDiagnostic = ""
            displayName = ""
            return@LaunchedEffect
        }
        SyncJobService.schedule(context)
        storeOptionsLoading = storeOptions.isEmpty()
        val result = withContext(Dispatchers.IO) { KunApi.loadStoreOptions(context, forceRefresh = true) }
        storeOptionsLoading = false
        if (!loggedIn) return@LaunchedEffect
        if (result.ok) {
            val storeChanged = currentStore != result.current
            storeOptions = result.stores
            currentStore = result.current
            if (storeChanged) snapshot = null
            storeOptionsError = result.message
            storeAccessDiagnostic = result.diagnostic
        } else {
            storeOptionsError = result.message
        }
        // Refresh with the now verified store, not an earlier pre-discovery scope.
        // A failed initial fetch also remains retryable instead of showing fake zero totals.
        // Cached data is only a quick offline view, never proof of fresh
        // authorization. Always revalidate against the server after startup.
        performRefresh(false, silent = snapshot != null)
    }
    LaunchedEffect(loggedIn) {
        if (loggedIn) displayName = withContext(Dispatchers.IO) { KunApi.userDisplayName(context) }
    }

    // Date selection is a UI-only operation over the complete, authorised
    // snapshot. Refilter locally instead of sending a redundant server request.
    // An explicitly created order still asks the server for a fresh delta.
    LaunchedEffect(loggedIn, dateRevision) {
        if (loggedIn && dateRevision > 0) {
            if (MobileDateFilterState.serverRefreshRevision == dateRevision) {
                performRefresh(false)
            } else {
                val current = snapshot
                if (current != null) {
                    val updated = withContext(Dispatchers.Default) {
                        CommerceParser.parse(current.raw)
                    }
                    // A store change/newer sync can replace the snapshot while
                    // parsing. Never reinstate an older tenant/store response.
                    if (loggedIn && snapshot?.raw === current.raw &&
                        MobileDateFilterState.revision == dateRevision) {
                        snapshot = updated
                    }
                }
            }
        }
    }
    // Keep the caller-ID cache current while customer service is visible too.
    // The orders tab now streams its own 40-order page every 10s, so the heavy
    // full-state download there drops to a caller-cache cadence of 30s.
    val operationalSyncMs = when (selected) {
        MobileV25Tab.CUSTOMER_SERVICE -> V25_OPERATIONAL_SYNC_MS
        MobileV25Tab.ORDERS -> V25_ORDERS_CALLER_SYNC_MS
        else -> V25_FOREGROUND_SYNC_MS
    }
    // The home screen renders the summary; the state poll above only keeps the
    // caller-ID cache current, so it no longer drives what the screen shows.
    LaunchedEffect(selected, dateRevision, loggedIn, currentStore) {
        if (loggedIn && selected == MobileV25Tab.HOME) loadSummary()
    }
    ForegroundPolling(
        key = Triple("home-summary", dateRevision, currentStore),
        enabled = loggedIn && selected == MobileV25Tab.HOME,
        intervalMillis = V25_HOME_SUMMARY_MS
    ) { loadSummary() }
    ForegroundPolling(loggedIn to selected, enabled = loggedIn && selected != MobileV25Tab.SETTINGS, intervalMillis = operationalSyncMs) {
        performRefresh(false, silent = true, minIntervalMs = operationalSyncMs)
    }

    LaunchedEffect(newOrdersNotice) {
        if (newOrdersNotice.isNotBlank()) {
            delay(5_000)
            newOrdersNotice = ""
        }
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        KunTheme {
            if (!loggedIn) {
                V25Login(
                    busy = loading,
                    message = message,
                    onLogin = { email, password ->
                        if (loading) return@V25Login
                        loading = true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) { KunApi.loginAndSync(context, email, password) }
                            loading = false
                            message = result.message
                            if (result.ok) {
                                // Never carry a previous account's Compose snapshot into login.
                                snapshot = null
                                loggedIn = true
                                lastSyncAt = CustomerCache.lastSyncedAt(context)
                                SyncJobService.schedule(context)
                            }
                        }
                    }
                )
            } else {
                Scaffold(
                    containerColor = KunColors.Ground,
                    topBar = {
                        TopAppBar(
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = KunV3.Navy,
                                titleContentColor = Color.White,
                                actionIconContentColor = Color.White,
                                navigationIconContentColor = Color.White
                            ),
                            title = {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                    Surface(color = Color.White, shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.size(38.dp)) {
                                        KunBrandMark(Modifier.padding(3.dp).size(32.dp))
                                    }
                                    Column {
                                        Text("كن أونلاين • ${selected.label}", color = Color.White,
                                            fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                                        val selectedStoreName = storeOptions.firstOrNull {
                                            it.clientId == currentStore.clientId && it.storeId == currentStore.storeId
                                        }?.storeName
                                        Text(
                                            selectedStoreName ?: "كن أونلاين • إدارة المتاجر",
                                            fontSize = 11.sp,
                                            color = Color.White.copy(alpha = .75f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            },
                            actions = {
                                if (selected == MobileV25Tab.HOME) {
                                    IconButton(onClick = { selected = MobileV25Tab.SETTINGS }) {
                                        Icon(Icons.Outlined.Settings, contentDescription = "الإعدادات")
                                    }
                                } else if (selected != MobileV25Tab.CUSTOMER_SERVICE) {
                                    IconButton(onClick = { selected = MobileV25Tab.CUSTOMER_SERVICE }) {
                                        Icon(Icons.Outlined.SupportAgent, contentDescription = "خدمة العملاء")
                                    }
                                }
                                IconButton(onClick = { showGlobalSearch = true }) {
                                    Icon(Icons.Outlined.Search, contentDescription = "بحث شامل في كل الطلبات")
                                }
                                IconButton(onClick = { refresh(true) }, enabled = !loading) {
                                    Icon(Icons.Outlined.Refresh, contentDescription = "تحديث البيانات")
                                }
                            }
                        )
                    },
                    bottomBar = {
                        NavigationBar(containerColor = KunColors.Surface, tonalElevation = 2.dp) {
                            val colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = KunColors.Chrome,
                                selectedTextColor = KunColors.Chrome,
                                indicatorColor = KunColors.ChromeSoft,
                                unselectedIconColor = KunColors.Ink3,
                                unselectedTextColor = KunColors.Ink2
                            )
                            NavigationBarItem(
                                selected = selected == MobileV25Tab.ORDERS,
                                onClick = { selected = MobileV25Tab.ORDERS },
                                icon = { Icon(Icons.Outlined.Inventory2, contentDescription = null) },
                                label = { Text("الطلبات") },
                                colors = colors
                            )
                            NavigationBarItem(
                                selected = selected == MobileV25Tab.CUSTOMER_SERVICE,
                                onClick = { selected = MobileV25Tab.CUSTOMER_SERVICE },
                                icon = { Icon(Icons.Outlined.SupportAgent, contentDescription = null) },
                                label = { Text("العملاء") },
                                colors = colors
                            )
                            NavigationBarItem(
                                selected = selected == MobileV25Tab.HOME,
                                onClick = { selected = MobileV25Tab.HOME },
                                icon = { KunRaisedHomeIcon(selected == MobileV25Tab.HOME) },
                                label = { Text("الرئيسية", fontWeight = FontWeight.ExtraBold, maxLines = 1) },
                                colors = colors
                            )
                            NavigationBarItem(
                                selected = false,
                                onClick = onOpenCollaboration,
                                icon = { Icon(Icons.Outlined.ChatBubbleOutline, contentDescription = null) },
                                label = { Text("التواصل") },
                                colors = colors
                            )
                            NavigationBarItem(
                                selected = false,
                                onClick = onOpenSystemSections,
                                icon = { Icon(Icons.Outlined.GridView, contentDescription = null) },
                                label = { Text("الأقسام") },
                                colors = colors
                            )
                        }
                    }
                ) { padding ->
                    Column(Modifier.fillMaxSize().padding(padding)) {
                        // Customer Service draws the period chip inside its own tab row, so the
                        // screen does not spend a full row on it before the search box.
                        if (selected != MobileV25Tab.CUSTOMER_SERVICE) MobileDateFilterBar()
                        Box(Modifier.fillMaxWidth().weight(1f)) {
                            when (selected) {
                                MobileV25Tab.HOME -> V25Home(
                                    snapshot = snapshot ?: CommerceSnapshot(),
                                    displayName = displayName,
                                    dataReady = snapshot != null,
                                    syncError = syncError,
                                    syncNotice = syncNotice,
                                    refreshing = refreshing,
                                    lastSyncAt = lastSyncAt,
                                    summary = summary,
                                    notificationsAllowed = android.os.Build.VERSION.SDK_INT < 33 ||
                                        OrderNotifications.permissionGranted(context),
                                    onEnableNotifications = { activity.requestOrderNotifications() },
                                    onRefresh = { refresh(true) },
                                    newOrdersNotice = newOrdersNotice,
                                    storeOptions = storeOptions,
                                    currentStore = currentStore,
                                    storeOptionsLoading = storeOptionsLoading,
                                    storeOptionsError = storeOptionsError,
                                    storeAccessDiagnostic = storeAccessDiagnostic,
                                    storeSwitching = loading,
                                    onRefreshStores = {
                                        if (!storeOptionsLoading && !loading) {
                                            storeOptionsLoading = true
                                            scope.launch {
                                                val latest = withContext(Dispatchers.IO) {
                                                    KunApi.loadStoreOptions(context, forceRefresh = true)
                                                }
                                                storeOptionsLoading = false
                                                if (latest.ok) {
                                                    val changed = currentStore != latest.current
                                                    storeOptions = latest.stores
                                                    currentStore = latest.current
                                                    storeOptionsError = latest.message
                                                    storeAccessDiagnostic = latest.diagnostic
                                                    if (changed) {
                                                        snapshot = null
                                                        performRefresh(true)
                                                    }
                                                } else {
                                                    storeOptionsError = latest.message
                                                }
                                            }
                                        }
                                    },
                                    onSelectStore = { option ->
                                        if (!loading) {
                                            loading = true
                                            scope.launch {
                                                val result = withContext(Dispatchers.IO) {
                                                    KunApi.selectStore(context, option)
                                                }
                                                if (result.ok) {
                                                    snapshot = null
                                                    summary = null
                                                    newOrdersNotice = ""
                                                    lastSyncAt = 0L
                                                    // The live new-order cursor belongs to the previous store.
                                                    KunCustomerServiceApi.resetLiveCursor(context)
                                                    currentStore = ScopeInfo(option.clientId, option.storeId)
                                                    message = result.message
                                                    loading = false
                                                    performRefresh(true)
                                                } else {
                                                    loading = false
                                                    storeOptionsError = result.message
                                                    val latest = withContext(Dispatchers.IO) {
                                                        KunApi.loadStoreOptions(context)
                                                    }
                                                    if (latest.ok) {
                                                        storeOptions = latest.stores
                                                        currentStore = latest.current
                                                        storeAccessDiagnostic = latest.diagnostic
                                                    }
                                                }
                                            }
                                        }
                                    },
                                    onOpenSections = onOpenSystemSections,
                                    onOpenOrders = { selected = MobileV25Tab.ORDERS },
                                    onOpenCustomerService = { selected = MobileV25Tab.CUSTOMER_SERVICE }
                                )
                                MobileV25Tab.ORDERS -> V25Orders(
                                    snapshot = snapshot ?: CommerceSnapshot(),
                                    currentStore = currentStore,
                                    onRefresh = { refresh(false) }
                                )
                                MobileV25Tab.CUSTOMER_SERVICE -> V25CustomerServiceHub(
                                    snapshot = snapshot ?: CommerceSnapshot(),
                                    onGlobalRefresh = { refresh(false) }
                                )
                                MobileV25Tab.SETTINGS -> V25Settings(
                                    activity = activity,
                                    snapshot = snapshot ?: CommerceSnapshot(),
                                    lastSyncAt = lastSyncAt,
                                    storeLabel = currentStore.storeId.ifBlank { "" }.let { id ->
                                        storeOptions.firstOrNull { it.storeId == id }?.storeName.orEmpty()
                                    },
                                    activeStore = storeOptions.firstOrNull {
                                        it.clientId == currentStore.clientId && it.storeId == currentStore.storeId
                                    },
                                    onOpenSections = onOpenSystemSections,
                                    onRefresh = { refresh(true) },
                                    onLogout = {
                                        KunApi.logout(context)
                                        loggedIn = false
                                        snapshot = null
                                        summary = null
                                        storeOptions = emptyList()
                                        currentStore = ScopeInfo()
                                        displayName = ""
                                        selected = MobileV25Tab.HOME
                                    }
                                )
                            }
                            if (loading) {
                                Column(Modifier.fillMaxWidth().align(Alignment.TopCenter)) {
                                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = KunColors.Pine, trackColor = KunColors.PineSoft)
                                    if (snapshot == null) {
                                        Text("جاري جلب البيانات وتجهيز طلبات المتجر…", modifier = Modifier.fillMaxWidth().padding(12.dp),
                                            color = KunColors.Chrome, style = MaterialTheme.typography.labelLarge)
                                    }
                                }
                            }
                        }
                    }
                }
                if (showGlobalSearch) {
                    GlobalOrderSearchDialog(
                        onDismiss = { showGlobalSearch = false },
                        onHome = {
                            showGlobalSearch = false
                            selected = MobileV25Tab.HOME
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun V25Login(busy: Boolean, message: String, onLogin: (String, String) -> Unit) {
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().background(KunV3.Background).verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier.fillMaxWidth().height(262.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(androidx.compose.ui.graphics.Brush.horizontalGradient(
                    listOf(KunV3.Navy, KunV3.Blue))),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(11.dp)
            ) {
                Surface(color = Color.White, shape = RoundedCornerShape(18.dp)) {
                    KunBrandMark(Modifier.padding(10.dp).size(65.dp))
                }
                Text("كن أونلاين", style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.ExtraBold, color = Color.White)
                Text("نظام إدارة التجارة الإلكترونية",
                    style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = .85f))
            }
        }
        Card(
            modifier = Modifier.padding(horizontal = 18.dp).offset(y = (-25).dp)
                .fillMaxWidth().widthIn(max = 460.dp),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = KunColors.Surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
        ) {
            Column(Modifier.fillMaxWidth().padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("أهلاً بعودتك", color = KunColors.Ink,
                    style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold)
                Text("سجّل دخولك بحسابك المسجل في كن أونلاين",
                    color = KunColors.Ink2, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = email, onValueChange = { email = it },
                    label = { Text("البريد الإلكتروني") },
                    leadingIcon = { Icon(Icons.Outlined.Email, contentDescription = null) },
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    singleLine = true, shape = KunRadius
                )
                OutlinedTextField(
                    value = password, onValueChange = { password = it },
                    label = { Text("كلمة المرور") },
                    leadingIcon = { Icon(Icons.Outlined.Lock, contentDescription = null) },
                    trailingIcon = {
                        IconButton(onClick = { showPassword = !showPassword }) {
                            Icon(if (showPassword) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                contentDescription = if (showPassword) "إخفاء كلمة المرور" else "إظهار كلمة المرور")
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    singleLine = true, shape = KunRadius
                )
                Button(
                    onClick = { onLogin(email.trim(), password) },
                    enabled = !busy && email.isNotBlank() && password.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp), shape = KunRadius
                ) {
                    if (busy) CircularProgressIndicator(Modifier.size(20.dp),
                        strokeWidth = 2.dp, color = Color.White)
                    else Text("تسجيل الدخول ←", fontWeight = FontWeight.ExtraBold)
                }
                if (message.isNotBlank()) {
                    Surface(
                        color = if (message.contains("تم")) KunColors.PineSoft else KunColors.BrickSoft,
                        shape = KunRadius, modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(message, modifier = Modifier.padding(12.dp),
                            color = if (message.contains("تم")) KunColors.Pine else KunColors.Brick)
                    }
                }
                Text("بيانات الموظفين وصلاحياتهم تدار من لوحة كن أونلاين",
                    color = KunColors.Ink3, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun V25Home(
    snapshot: CommerceSnapshot,
    displayName: String,
    dataReady: Boolean,
    syncError: String,
    syncNotice: String,
    refreshing: Boolean,
    lastSyncAt: Long,
    summary: MobileSummary?,
    notificationsAllowed: Boolean,
    onEnableNotifications: () -> Unit,
    onRefresh: () -> Unit,
    newOrdersNotice: String,
    storeOptions: List<MobileStoreOption>,
    currentStore: ScopeInfo,
    storeOptionsLoading: Boolean,
    storeOptionsError: String,
    storeAccessDiagnostic: String,
    storeSwitching: Boolean,
    onRefreshStores: () -> Unit,
    onSelectStore: (MobileStoreOption) -> Unit,
    onOpenSections: () -> Unit,
    onOpenOrders: () -> Unit,
    onOpenCustomerService: () -> Unit
) {
    val orders = snapshot.orders
    val periodLabel = MobileDateFilterState.periodLabel
    val contactClaimIds = remember(snapshot.raw) {
        val active = mutableSetOf<String>()
        val rawOrders = snapshot.raw.optJSONArray("orders")
        if (rawOrders != null) for (index in 0 until rawOrders.length()) {
            val raw = rawOrders.optJSONObject(index) ?: continue
            val claim = raw.optString("contactClaimUserId").ifBlank { raw.optString("contact_claim_user_id") }
            if (claim.isNotBlank() && raw.optString("state") in setOf("pending", "new"))
                active.add(raw.optString("id"))
        }
        active
    }
    val homeContext = LocalContext.current
    val statusRows = remember(orders, contactClaimIds) {
        val contacting = orders.count { it.state == "contacting" || it.id in contactClaimIds }
        val pending = orders.count { it.state in setOf("pending", "new") && it.id !in contactClaimIds }
        val confirmed = orders.count { it.state == "confirmed" }
        val noAnswer = orders.count { it.state == "no_answer" }
        val cancelled = orders.count { it.state == "cancelled" }
        val other = (orders.size - pending - contacting - confirmed - noAnswer - cancelled).coerceAtLeast(0)
        listOf(
            V25StatusStat("في انتظار التأكيد", pending, Icons.Outlined.Schedule, KunColors.Gold),
            V25StatusStat("جاري التأكيد", contacting, Icons.Outlined.PhoneInTalk, KunColors.Chrome),
            V25StatusStat("تم التأكيد", confirmed, Icons.Outlined.CheckCircle, KunColors.Pine),
            V25StatusStat("العميل لا يرد", noAnswer, Icons.Outlined.PhoneMissed, KunColors.Gold),
            V25StatusStat("العميل لغى", cancelled, Icons.Outlined.Cancel, KunColors.Brick),
            V25StatusStat("باقي الحالات", other, Icons.Outlined.LocalShipping, KunColors.Ink2)
        )
    }
    val countBase = orders.size.coerceAtLeast(1)
    val rawOrderCount = remember(snapshot.raw) { snapshot.raw.optJSONArray("orders")?.length() ?: 0 }
    var activeLocal by remember { mutableIntStateOf(0) }
    var callerCacheCount by remember { mutableIntStateOf(0) }
    LaunchedEffect(lastSyncAt, currentStore) {
        val (activeCalls, cachedCount) = withContext(Dispatchers.IO) {
            CallActivityStore.active(homeContext).size to CustomerCache.count(homeContext)
        }
        activeLocal = activeCalls
        callerCacheCount = cachedCount
    }
    // Store switching moved out of the scrolling home feed into one dialog row.
    var storePickerOpen by remember { mutableStateOf(false) }
    if (storePickerOpen) {
        AlertDialog(
            onDismissRequest = { storePickerOpen = false },
            title = { Text("اختيار المتجر", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    storeOptions.forEach { option ->
                        val active = option.clientId == currentStore.clientId && option.storeId == currentStore.storeId
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(KunRadius)
                                .background(if (active) KunColors.ChromeSoft else Color.Transparent)
                                .clickable(enabled = !storeSwitching) {
                                    storePickerOpen = false
                                    if (!active) onSelectStore(option)
                                }
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                if (active) Icons.Outlined.CheckCircle else Icons.Outlined.Storefront,
                                contentDescription = null, tint = KunColors.Chrome, modifier = Modifier.size(19.dp)
                            )
                            Spacer(Modifier.width(9.dp))
                            Column(Modifier.weight(1f)) {
                                Text(option.storeName, fontWeight = FontWeight.Bold, color = KunColors.Ink,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(option.clientName, color = KunColors.Ink2,
                                    style = MaterialTheme.typography.labelSmall, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                            }
                            if (active) Text("النشط", color = KunColors.Pine, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { storePickerOpen = false }) { Text("إغلاق") }
            }
        )
    }
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 14.dp),
        contentPadding = PaddingValues(top = 16.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                KunGreetingHero(name = displayName, period = periodLabel)
            }
        }
        if (!notificationsAllowed) {
            item {
                // A denied permission used to fail silently: the phone never rang again
                // and nothing on screen said why.
                Surface(color = KunColors.GoldSoft, shape = KunRadius, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Icon(
                            Icons.Outlined.NotificationsOff, contentDescription = null,
                            tint = KunColors.Gold, modifier = Modifier.size(18.dp)
                        )
                        Text(
                            "الإشعارات مقفولة — مش هتسمع صوت الأوردر الجديد",
                            color = KunColors.Ink, fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 2, modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = onEnableNotifications,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) { Text("تفعيل", maxLines = 1) }
                    }
                }
            }
        }
        item {
            val activeStore = storeOptions.firstOrNull {
                it.clientId == currentStore.clientId && it.storeId == currentStore.storeId
            }
            // One compact store row: the previous card spent a third of the screen
            // on a single choice and pushed every number below the fold.
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = KunRadius,
                colors = CardDefaults.cardColors(containerColor = KunColors.Surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        Modifier.size(38.dp).background(KunColors.ChromeSoft, RoundedCornerShape(12.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Outlined.Storefront, contentDescription = null, tint = KunColors.Chrome, modifier = Modifier.size(20.dp))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            activeStore?.storeName ?: "اختيار المتجر",
                            color = KunColors.Ink, fontWeight = FontWeight.ExtraBold,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            when {
                                storeOptionsLoading && storeOptions.isEmpty() -> "جاري تحميل المتاجر…"
                                storeOptions.isEmpty() -> "لا توجد متاجر متاحة للحساب"
                                storeOptions.size > 1 -> "المتجر النشط • ${storeOptions.size} متاجر متاحة"
                                else -> "المتجر النشط • متجر واحد متاح"
                            },
                            color = KunColors.Ink3, style = MaterialTheme.typography.labelSmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (storeOptions.size > 1) {
                        TextButton(onClick = { storePickerOpen = true }, enabled = !storeSwitching) {
                            Text("تبديل", maxLines = 1)
                        }
                    }
                    IconButton(
                        onClick = onRefreshStores,
                        enabled = !storeOptionsLoading && !storeSwitching,
                        modifier = Modifier.size(38.dp)
                    ) {
                        if (storeOptionsLoading) CircularProgressIndicator(
                            Modifier.size(16.dp), strokeWidth = 2.dp, color = KunColors.Chrome
                        ) else Icon(
                            Icons.Outlined.Refresh, contentDescription = "تحديث المتاجر",
                            tint = KunColors.Ink3, modifier = Modifier.size(19.dp)
                        )
                    }
                }
                if (storeOptionsError.isNotBlank() || storeAccessDiagnostic.isNotBlank()) {
                    Column(
                        Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 9.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        if (storeOptionsError.isNotBlank()) Text(
                            if (storeOptions.isEmpty()) "تعذر تحديث المتاجر. استخدم زر التحديث."
                            else "المتاجر المعروضة محفوظة من آخر تحديث ناجح.",
                            color = KunColors.Ink2, style = MaterialTheme.typography.labelSmall
                        )
                        if (storeAccessDiagnostic.isNotBlank()) Text(
                            storeAccessDiagnostic, color = KunColors.Chrome, style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }
        }
        if (newOrdersNotice.isNotBlank()) {
            item {
                Surface(color = KunColors.PineSoft, shape = KunRadius) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.NotificationsActive, contentDescription = null, tint = KunColors.Pine)
                        Spacer(Modifier.width(8.dp))
                        Text(newOrdersNotice, color = KunColors.Pine, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
        if (syncError.isNotBlank()) {
            item {
                Surface(color = KunColors.BrickSoft, shape = KunRadius, modifier = Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text("تعذر تحديث بيانات الطلبات", color = KunColors.Brick, fontWeight = FontWeight.Bold)
                        Text(syncError, color = KunColors.Ink2, style = MaterialTheme.typography.labelSmall)
                        TextButton(onClick = onRefresh, contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp)) {
                            Text("إعادة محاولة التحميل")
                        }
                    }
                }
            }
        } else if (refreshing || syncNotice.isNotBlank()) {
            item {
                // A normal refresh is a quiet strip, never a red failure card.
                Surface(
                    color = if (refreshing) KunColors.ChromeSoft else KunColors.Surface,
                    shape = KunRadius,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        if (refreshing) CircularProgressIndicator(
                            Modifier.size(15.dp), strokeWidth = 2.dp, color = KunColors.Chrome
                        ) else Icon(
                            Icons.Outlined.CloudDone, contentDescription = null,
                            tint = KunColors.Ink3, modifier = Modifier.size(17.dp)
                        )
                        Text(
                            if (refreshing) "جاري تحديث البيانات" else syncNotice,
                            color = if (refreshing) KunColors.Chrome else KunColors.Ink2,
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (lastSyncAt > 0) Text(
                            "آخر تحديث ${v25Clock(lastSyncAt)}",
                            color = KunColors.Ink3, style = MaterialTheme.typography.labelSmall, maxLines = 1
                        )
                    }
                }
            }
        }
        if (dataReady && orders.isEmpty() && rawOrderCount > 0) {
            item {
                KunSectionCard {
                    Text("لا توجد طلبات في $periodLabel، لكن توجد $rawOrderCount طلب في الفترات الأخرى.", color = KunColors.Ink2)
                    TextButton(onClick = { MobileDateFilterState.select(MobileDatePreset.ALL) }) { Text("عرض كل الطلبات") }
                }
            }
        }
        item {
            // Same headline numbers the web command center leads with, computed from
            // the orders already on the device (no extra request on the home screen).
            val snapshotMetrics = remember(snapshot) { v25HomeMetrics(snapshot.orders) }
            val metrics = remember(summary, snapshotMetrics) {
                summary?.let { v25SummaryMetrics(it, snapshotMetrics.profit) } ?: snapshotMetrics
            }
            val metricsReady = summary != null || dataReady
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    V25MetricTile("الإيرادات المحصلة", if (metricsReady) v25Money(metrics.revenue) else "—",
                        if (metricsReady && metrics.delivered > 0) "من ${metrics.delivered} أوردر مسلّم ومحصّل"
                        else "من الأوردرات المسلّمة والمحصّلة",
                        KunColors.Pine, Modifier.weight(1f))
                    V25MetricTile("الربح بعد التكاليف", if (dataReady) v25Money(metrics.profit) else "—",
                        "للطلبات المؤكدة قبل الإعلانات", if (metrics.profit >= 0) KunColors.Chrome else KunColors.Brick, Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    V25MetricTile("نسبة التأكيد", if (metricsReady) metrics.confirmRate else "—",
                        "${metrics.confirmed} من ${metrics.totalOrders} طلب", KunColors.Gold, Modifier.weight(1f))
                    V25MetricTile("نسبة التسليم", if (metricsReady) metrics.deliveryRate else "—",
                        "${metrics.delivered} من ${metrics.totalOrders} طلب", KunColors.Pine, Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    V25MetricTile("متوسط قيمة الطلب", if (metricsReady) v25Money(metrics.aov) else "—",
                        "لكل طلب في الفترة", KunColors.Chrome, Modifier.weight(1f))
                    V25MetricTile("إجمالي الطلبات", if (metricsReady) metrics.totalOrders.toString() else "—",
                        if (metricsReady) "${v25Money(metrics.revenueAll)} إجمالي القيمة" else "—", KunColors.Ink2, Modifier.weight(1f))
                }
            }
        }
        if (!summary?.recent.isNullOrEmpty()) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("آخر الطلبات", style = MaterialTheme.typography.titleMedium,
                            color = KunColors.Ink, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        TextButton(onClick = onOpenOrders) { Text("عرض الكل", maxLines = 1) }
                    }
                    Card(
                        modifier = Modifier.fillMaxWidth(), shape = KunRadius,
                        colors = CardDefaults.cardColors(containerColor = KunColors.Surface)
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            summary?.recent?.forEachIndexed { index, order ->
                                if (index > 0) HorizontalDivider(color = KunColors.Surface2, thickness = 1.dp)
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 13.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                        Text(
                                            order.name.ifBlank { "عميل" },
                                            color = KunColors.Ink, fontWeight = FontWeight.Bold,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            listOfNotNull(
                                                v25VisibleOrderRef(order.reference, "").takeIf { it.isNotBlank() }?.let { "#$it" },
                                                v25State(order.state)
                                            ).joinToString(" • "),
                                            color = KunColors.Ink2, style = MaterialTheme.typography.labelSmall,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Text(
                                        v25Money(order.total), color = KunColors.Ink,
                                        fontWeight = FontWeight.Bold, maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        item {
            Text("حالات الطلبات • العدد والنسبة من إجمالي الفترة", style = MaterialTheme.typography.titleMedium,
                color = KunColors.Ink, fontWeight = FontWeight.Bold)
        }
        statusRows.chunked(3).forEach { row ->
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { status ->
                        V25StatusTile(status, countBase, dataReady, Modifier.weight(1f))
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
        item {
            if (dataReady) KunSevenDayOrdersTrend(snapshot.raw)
            else KunSectionCard { Text("جاري تجهيز بيانات الطلبات…", color = KunColors.Ink2) }
        }
        item {
            KunSectionCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Apps, contentDescription = null, tint = KunColors.Chrome)
                    Spacer(Modifier.width(7.dp))
                    Text("إجراءات سريعة", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onOpenOrders, modifier = Modifier.weight(1f).heightIn(min = 50.dp), shape = KunRadius) {
                        Icon(Icons.Outlined.ShoppingBag, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("الطلبات", maxLines = 1)
                    }
                    OutlinedButton(onClick = onOpenCustomerService, modifier = Modifier.weight(1f).heightIn(min = 50.dp), shape = KunRadius) {
                        Icon(Icons.Outlined.SupportAgent, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("العملاء", maxLines = 1)
                    }
                }
                OutlinedButton(onClick = onOpenSections, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = KunRadius) {
                    Icon(Icons.Outlined.GridView, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(7.dp))
                    Text("المخزون • الطباعة • المالية • الحملات وباقي الأقسام")
                }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                V25SummaryTile("Caller ID", callerCacheCount.toString(),
                    Icons.Outlined.ContactPhone, KunColors.Chrome, Modifier.weight(1f))
                V25SummaryTile("جاري التواصل", activeLocal.toString(),
                    Icons.Outlined.SupportAgent, KunColors.Gold, Modifier.weight(1f))
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("أحدث الطلبات • $periodLabel", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                TextButton(onClick = onOpenOrders) { Text("عرض الكل") }
            }
        }
        if (!dataReady) {
            item {
                KunSectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp,
                            color = KunColors.Chrome)
                        Text("جاري جمع أحدث الطلبات من المتجر…", color = KunColors.Ink2)
                    }
                }
            }
        } else if (orders.isEmpty()) {
            item { V25Empty(if (syncError.isNotBlank()) "تعذر تحديث الطلبات — جرّب إعادة التحميل" else "لا توجد طلبات في الفترة المختارة") }
        } else {
            items(orders.take(6), key = { it.id }) { order -> V25CompactOrder(order) }
        }
    }
}

private data class V25StatusStat(val label: String, val count: Int, val icon: ImageVector, val tone: Color)

internal data class V25HomeMetrics(
    val revenue: Double,
    val profit: Double,
    val confirmRate: String,
    val deliveryRate: String,
    val aov: Double,
    val confirmed: Int,
    val delivered: Int,
    val totalOrders: Int = 0,
    val revenueAll: Double = 0.0
)

/** Headline numbers straight from the server aggregate for the selected period. */
internal fun v25SummaryMetrics(summary: MobileSummary, profitFallback: Double): V25HomeMetrics = V25HomeMetrics(
    revenue = summary.revenueCollected,
    profit = profitFallback,
    confirmRate = String.format(Locale.US, "%.1f%%", summary.confirmationRate),
    deliveryRate = String.format(Locale.US, "%.1f%%", summary.deliveryRate),
    aov = summary.averageOrderValue,
    confirmed = summary.count("confirmed", "preparing", "shipped", "signed", "collected"),
    delivered = summary.count("signed", "collected"),
    totalOrders = summary.total,
    revenueAll = summary.revenueAll
)

/** Headline numbers staff act on, derived only from the authorised orders on the device. */
internal fun v25HomeMetrics(orders: List<OrderUi>): V25HomeMetrics {
    val confirmedStates = setOf("confirmed", "preparing", "shipped", "signed", "collected")
    val delivered = orders.count { it.state == "signed" || it.state == "collected" }
    val confirmedOrders = orders.filter { it.state in confirmedStates }
    val confirmed = confirmedOrders.size
    val revenue = orders.filter { it.state == "signed" || it.state == "collected" }.sumOf { it.total }
    val gross = orders.sumOf { it.total }
    val confirmedGross = confirmedOrders.sumOf { it.total }
    val confirmedCosts = confirmedOrders.sumOf { it.productCost + it.shippingCost + it.otherCost }
    val size = orders.size
    fun pct(part: Int) = if (size == 0) "—" else String.format(Locale.US, "%.0f%%", part * 100.0 / size)
    return V25HomeMetrics(
        revenue = revenue,
        profit = confirmedGross - confirmedCosts,
        confirmRate = pct(confirmed),
        deliveryRate = pct(delivered),
        aov = if (size == 0) 0.0 else gross / size,
        confirmed = confirmed,
        delivered = delivered,
        totalOrders = size,
        revenueAll = gross
    )
}

@Composable
private fun V25MetricTile(
    title: String, value: String, hint: String, tone: Color, modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier, shape = KunRadius,
        colors = CardDefaults.cardColors(containerColor = KunColors.Surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, color = KunColors.Ink2, style = MaterialTheme.typography.labelMedium, maxLines = 1)
            Text(value, color = KunColors.Ink, style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Ltr),
                fontWeight = FontWeight.ExtraBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(hint, color = KunColors.Ink3, style = MaterialTheme.typography.labelSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Box(Modifier.width(28.dp).height(3.dp).clip(KunRadius).background(tone))
        }
    }
}

@Composable
private fun V25SummaryTile(
    title: String, value: String, icon: ImageVector, tone: Color, modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.aspectRatio(1f), shape = KunRadius,
        colors = CardDefaults.cardColors(containerColor = KunColors.Surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Icon(icon, contentDescription = null, tint = tone, modifier = Modifier.size(23.dp))
            Text(title, color = KunColors.Ink2, style = MaterialTheme.typography.labelMedium, maxLines = 2)
            Text(value, color = KunColors.Ink, style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.ExtraBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Box(Modifier.width(36.dp).height(4.dp).clip(KunRadius).background(tone))
        }
    }
}

@Composable
private fun V25StatusTile(
    stat: V25StatusStat, base: Int, dataReady: Boolean, modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.aspectRatio(1f), shape = KunRadius,
        colors = CardDefaults.cardColors(containerColor = stat.tone.copy(alpha = .085f)),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Icon(stat.icon, contentDescription = null, tint = stat.tone, modifier = Modifier.size(20.dp))
            Text(stat.label, color = KunColors.Ink2, style = MaterialTheme.typography.labelMedium, maxLines = 2)
            Text(if (dataReady) "${stat.count} طلب" else "—", fontWeight = FontWeight.Bold,
                color = KunColors.Ink, style = MaterialTheme.typography.titleMedium)
            Text(if (dataReady) String.format(Locale.US, "%.1f%%", stat.count * 100.0 / base) else "—",
                color = stat.tone, style = MaterialTheme.typography.labelLarge)
            LinearProgressIndicator(
                progress = { if (dataReady) stat.count.toFloat() / base else 0f },
                modifier = Modifier.fillMaxWidth().height(4.dp),
                color = stat.tone, trackColor = KunColors.Ground
            )
        }
    }
}

@Composable
private fun V25Orders(snapshot: CommerceSnapshot, currentStore: ScopeInfo, onRefresh: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var appliedQuery by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(V25OrderFilter.ALL) }
    var rows by remember { mutableStateOf<List<OrderUi>>(emptyList()) }
    var total by remember { mutableIntStateOf(0) }
    var counts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var busy by remember { mutableStateOf(false) }
    var loadingMore by remember { mutableStateOf(false) }
    var loadedOnce by remember { mutableStateOf(false) }
    var pageError by remember { mutableStateOf("") }
    var unsupported by remember { mutableStateOf(false) }
    val dateRevision = MobileDateFilterState.revision
    val queryKey = "${currentStore.clientId}|${currentStore.storeId}|$appliedQuery|$dateRevision|${filter.serverTab}"
    var activeQueryKey by remember { mutableStateOf("") }

    // One server request per typing pause instead of one per keystroke.
    LaunchedEffect(query) {
        val next = query.trim()
        if (next == appliedQuery) return@LaunchedEffect
        delay(350)
        appliedQuery = next
    }

    suspend fun loadPage(offset: Int, resetOnChange: Boolean = false) {
        val requestedKey = queryKey
        if (offset == 0) {
            if (busy && activeQueryKey == requestedKey) return
            busy = true
            if (resetOnChange || activeQueryKey != requestedKey) {
                rows = emptyList()
                loadedOnce = false
            }
            activeQueryKey = requestedKey
        } else {
            if (loadingMore || busy) return
            loadingMore = true
        }
        val range = MobileDateFilterState.bounds()
        val (from, to) = ordersPageRange(range.start, range.end)
        val result = withContext(Dispatchers.IO) {
            KunOrdersPageApi.fetch(
                context, offset = offset, limit = KunOrdersPageApi.PAGE_SIZE,
                query = appliedQuery, from = from, to = to, tab = filter.serverTab
            )
        }
        if (queryKey != requestedKey) return
        busy = false
        loadingMore = false
        loadedOnce = true
        if (result.unsupported) {
            // Older server: keep the previous full-snapshot behaviour instead of an empty screen.
            unsupported = true
            return
        }
        if (!result.ok) {
            pageError = result.message
            return
        }
        unsupported = false
        pageError = ""
        counts = result.counts
        total = result.total
        val fresh = result.orders.distinctBy { it.id }
        if (offset == 0) {
            val freshIds = fresh.mapTo(HashSet()) { it.id }
            val merged = if (rows.size <= fresh.size) fresh else fresh + rows.filter { it.id !in freshIds }
            if (merged != rows) rows = merged
        } else if (fresh.isNotEmpty()) {
            rows = (rows + fresh).distinctBy { it.id }
        }
    }

    LaunchedEffect(queryKey) { loadPage(0, resetOnChange = true) }

    // Light sync: a 40-order page every 10s instead of the whole state download.
    ForegroundPolling(queryKey, intervalMillis = 10_000L) { loadPage(0) }

    val visible = remember(rows, filter, unsupported, snapshot.orders) {
        val source = if (unsupported) snapshot.orders else rows
        if (filter == V25OrderFilter.ALL) source else source.filter { it.state in filter.states }
    }
    val chipTotal = when {
        unsupported -> visible.size
        filter == V25OrderFilter.ALL -> total
        else -> ordersPageTabCounts(counts, filter.states)
    }

    Column(Modifier.fillMaxSize()) {
        // Compact header: the app bar already names the section, so the title/subtitle block is
        // gone and everything else is one notch denser. The first card moves up ~100dp.
        Column(
            Modifier.fillMaxWidth().background(KunColors.Surface)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().height(46.dp),
                placeholder = { Text("ابحث بالعميل أو الهاتف أو رقم الطلب", fontSize = 13.sp) },
                leadingIcon = { Icon(Icons.Outlined.Search, null, Modifier.size(18.dp)) },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium,
                shape = RoundedCornerShape(14.dp)
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                V25OrderFilter.entries.forEach { item ->
                    KunDenseChip(
                        selected = filter == item,
                        onClick = { filter = item },
                        label = item.label
                    )
                }
            }
            // The counter sits on its own thin line: inside the scrolling chip row it was the
            // first thing to get clipped on a narrow phone.
            Text(
                if (unsupported) "${visible.size} طلب • ${MobileDateFilterState.periodLabel}"
                else "$chipTotal طلب • معروض ${visible.size}",
                color = KunColors.Ink3,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1
            )
            if (pageError.isNotBlank()) {
                Text(pageError, color = KunColors.Brick, style = MaterialTheme.typography.bodySmall)
            }
        }
        when {
            visible.isEmpty() && !loadedOnce -> Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = KunColors.Chrome)
            }
            visible.isEmpty() -> Column(
                Modifier.fillMaxSize().padding(16.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                V25Empty(if (pageError.isNotBlank()) "تعذر تحميل الطلبات" else "لا توجد طلبات مطابقة في الصفحات المحمّلة")
                if (!unsupported && rows.size < total) {
                    Spacer(Modifier.height(10.dp))
                    TextButton(
                        onClick = { scope.launch { loadPage(rows.size) } },
                        enabled = !loadingMore
                    ) { Text(if (loadingMore) "جاري التحميل…" else "تحميل المزيد (${rows.size} من $total)") }
                }
            }
            else -> LazyColumn(
                Modifier.fillMaxSize().padding(horizontal = 16.dp),
                contentPadding = PaddingValues(top = 14.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(11.dp)
            ) {
                items(visible, key = { it.id }) { order ->
                    V25OrderCard(
                        order = order,
                        onCall = {
                            CallActivityStore.mark(context, order.id, order.phone, false)
                            scope.launch(Dispatchers.IO) {
                                KunCustomerServiceApi.logContact(context, order.id, "phone", "call")
                                withContext(Dispatchers.Main) { onRefresh() }
                            }
                            v25Dial(context, order.phone)
                        },
                        onWhatsApp = { v25WhatsApp(context, order.phone) },
                        onEditShipping = { openCustomerServiceJntEditor(context, order.id, order.storeId) }
                    )
                }
                if (!unsupported && rows.size < total) {
                    item {
                        TextButton(
                            onClick = { scope.launch { loadPage(rows.size) } },
                            enabled = !loadingMore,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(if (loadingMore) "جاري التحميل…" else "تحميل المزيد (${rows.size} من $total)") }
                    }
                }
            }
        }
    }
}

@Composable
private fun V25CustomerServiceHub(snapshot: CommerceSnapshot, onGlobalRefresh: () -> Unit) {
    var contacting by remember { mutableStateOf(false) }
    val dateRevision = MobileDateFilterState.revision
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().background(KunColors.Surface).padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            KunDenseChip(
                selected = !contacting,
                onClick = { contacting = false },
                label = "لوحة خدمة العملاء",
                leadingIcon = Icons.Outlined.SupportAgent
            )
            KunDenseChip(
                selected = contacting,
                onClick = { contacting = true },
                label = "جاري التواصل",
                leadingIcon = Icons.Outlined.PhoneInTalk,
                selectedContainer = KunColors.GoldSoft,
                selectedContent = KunColors.Gold
            )
            Spacer(Modifier.weight(1f))
            MobileDateChip()
        }
        key(dateRevision) {
            if (contacting) V25Contacting(onGlobalRefresh)
            else V23CustomerService(snapshot = snapshot, onGlobalRefresh = onGlobalRefresh)
        }
    }
}

@Composable
private fun V25Contacting(onGlobalRefresh: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var board by remember { mutableStateOf(CustomerServiceBoardResult(false, "جاري التحميل…")) }
    var loading by remember { mutableStateOf(true) }
    var tick by remember { mutableLongStateOf(System.currentTimeMillis()) }

    suspend fun loadBoard() {
        val result = withContext(Dispatchers.IO) { KunCustomerServiceApi.fetchBoard(context, state = "contacting") }
        board = result
        loading = false
        tick = System.currentTimeMillis()
    }

    ForegroundPolling(Unit, intervalMillis = V25_CONTACT_REFRESH_MS) {
        loadBoard()
    }

    val local = remember(tick) { CallActivityStore.active(context, tick).associateBy { it.orderId } }
    val rows = remember(board.orders, local, tick) {
        board.orders.filter { order ->
            local.containsKey(order.id) || v25RecentCallAt(order, tick) > 0L
        }.sortedByDescending { order -> maxOf(local[order.id]?.startedAt ?: 0L, v25RecentCallAt(order, tick)) }
    }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 14.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp)
    ) {
        item {
            Surface(color = KunColors.GoldSoft, shape = KunRadius, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(9.dp).background(KunColors.Gold, CircleShape))
                        Spacer(Modifier.width(8.dp))
                        Text("جاري التواصل", fontWeight = FontWeight.ExtraBold, color = KunColors.Ink)
                        Spacer(Modifier.weight(1f))
                        Text(rows.size.toString(), color = KunColors.Gold, fontWeight = FontWeight.ExtraBold)
                    }
                    Text("أي مكالمة مرتبطة بأوردر تظهر هنا تلقائيًا أثناء المتابعة", color = KunColors.Ink2, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (loading && board.orders.isEmpty()) {
            item { LinearProgressIndicator(Modifier.fillMaxWidth(), color = KunColors.Pine) }
        }
        if (!board.ok && !loading) {
            item {
                Surface(color = KunColors.BrickSoft, shape = KunRadius, modifier = Modifier.fillMaxWidth()) {
                    Text(board.message, color = KunColors.Brick, modifier = Modifier.padding(14.dp))
                }
            }
        } else if (!loading && rows.isEmpty()) {
            item { V25Empty("لا يوجد أوردر جاري التواصل عليه الآن") }
        } else {
            items(rows, key = { it.id }) { order ->
                val activity = local[order.id]
                V25ContactCard(
                    order = order,
                    direction = when {
                        activity?.incoming == true -> "مكالمة واردة"
                        activity != null -> "مكالمة صادرة"
                        else -> "مكالمة مسجلة"
                    },
                    onCall = {
                        CallActivityStore.mark(context, order.id, order.phone, false)
                        scope.launch(Dispatchers.IO) {
                            KunCustomerServiceApi.logContact(context, order.id, "phone", "call")
                            loadBoard()
                            withContext(Dispatchers.Main) { onGlobalRefresh() }
                        }
                        v25Dial(context, order.phone)
                    },
                    onWhatsApp = { v25WhatsApp(context, order.phone) },
                    onEditShipping = { openCustomerServiceJntEditor(context, order.id, order.storeId) }
                )
            }
        }
    }
}

@Composable
private fun V25ContactCard(order: CsOrderUi, direction: String, onCall: () -> Unit, onWhatsApp: () -> Unit, onEditShipping: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = KunRadiusLarge,
        colors = CardDefaults.cardColors(containerColor = KunColors.Surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(46.dp).background(KunColors.GoldSoft, CircleShape), contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.PhoneInTalk, null, tint = KunColors.Gold)
                }
                Spacer(Modifier.width(11.dp))
                Column(Modifier.weight(1f)) {
                    Text(order.name.ifBlank { "عميل" }, fontWeight = FontWeight.ExtraBold, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(listOf(v25VisibleOrderRef(order.ref,order.source).takeIf { it.isNotBlank() }?.let { "#$it" },direction).filterNotNull().joinToString(" • "), color = KunColors.Ink2, style = MaterialTheme.typography.bodySmall)
                }
                V25StatusPill(order.state)
            }
            KunPaymentBadge(order.paymentStatus)
            Text(order.phone.ifBlank { "بدون رقم هاتف" }, color = KunColors.Chrome, fontWeight = FontWeight.Bold)
            if (order.product.isNotBlank()) Text("${order.product} × ${order.qty}", color = KunColors.Ink2)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(v25Money(order.total), fontWeight = FontWeight.ExtraBold, color = KunColors.Ink, modifier = Modifier.weight(1f))
                if (order.contactCount > 0) Text("${order.contactCount} تواصل", color = KunColors.Ink3, style = MaterialTheme.typography.bodySmall)
            }
            if (order.awb.isBlank() && order.state.lowercase() !in setOf("shipping","in_shipping","shipped","signed","collected","delivered","returned","cancelled","completed")) {
                OutlinedButton(onClick = onEditShipping, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Outlined.EditLocationAlt, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("تعديل شحن J&T")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onCall, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Outlined.Call, null)
                    Spacer(Modifier.width(6.dp))
                    Text("اتصال")
                }
                OutlinedButton(onClick = onWhatsApp, modifier = Modifier.weight(1f)) {
                    Text("واتساب")
                }
            }
        }
    }
}

@Composable
private fun V25OrderCard(order: OrderUi, onCall: () -> Unit, onWhatsApp: () -> Unit, onEditShipping: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = KunRadiusLarge,
        colors = CardDefaults.cardColors(containerColor = KunColors.Surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(order.name.ifBlank { "عميل" }, fontWeight = FontWeight.ExtraBold, fontSize = 17.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(v25Money(order.total), color = KunColors.Ink, fontWeight = FontWeight.ExtraBold,
                    fontSize = 16.sp, maxLines = 1)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    listOfNotNull(
                        v25VisibleOrderRef(order.ref, order.source).takeIf { it.isNotBlank() }?.let { "#$it" },
                        order.phone.takeIf { it.isNotBlank() },
                        order.product.takeIf { it.isNotBlank() }?.let { if (order.qty > 1) "$it × ${order.qty}" else it }
                    ).joinToString(" • "),
                    color = KunColors.Ink2, style = MaterialTheme.typography.labelMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                )
                V25StatusPill(order.state)
            }
            if (order.gov.isNotBlank() || order.address.isNotBlank()) {
                Text(
                    callerCompactAddress(order.gov, order.address),
                    color = KunColors.Ink3, style = MaterialTheme.typography.labelSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
            KunPaymentBadge(order.paymentStatus)
            if (order.lastEditBy.isNotBlank()) Text("تم التعديل بواسطة ${order.lastEditBy} ${order.lastEditAt.take(10)}",
                color = KunColors.Pine, style = MaterialTheme.typography.labelSmall)
            val shippingEditable = order.awb.isBlank() && order.state.lowercase() !in
                setOf("shipping", "in_shipping", "shipped", "signed", "collected", "delivered", "returned", "cancelled", "completed")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = onCall, enabled = order.phone.isNotBlank(),
                    modifier = Modifier.weight(1f).heightIn(min = 44.dp), shape = KunRadius) {
                    Icon(Icons.Outlined.Call, null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("اتصال", maxLines = 1)
                }
                OutlinedButton(onClick = onWhatsApp, enabled = order.phone.isNotBlank(),
                    modifier = Modifier.weight(1f).heightIn(min = 44.dp), shape = KunRadius) {
                    Text("واتساب", maxLines = 1)
                }
                OutlinedButton(onClick = onEditShipping, enabled = shippingEditable,
                    modifier = Modifier.size(44.dp), shape = KunRadius,
                    contentPadding = PaddingValues(0.dp)) {
                    Icon(Icons.Outlined.EditLocationAlt, contentDescription = "تعديل بيانات شحن J&T",
                        modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

@Composable
private fun V25CompactOrder(order: OrderUi) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = KunColors.Surface),
        shape = KunRadius
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(42.dp).background(KunColors.Surface2, CircleShape), contentAlignment = Alignment.Center) {
                Text(order.name.take(1).ifBlank { "ع" }, color = KunColors.Chrome, fontWeight = FontWeight.ExtraBold)
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(order.name.ifBlank { "عميل" }, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(listOf(v25VisibleOrderRef(order.ref,order.source).takeIf { it.isNotBlank() }?.let { "#$it" },v25State(order.state)).filterNotNull().joinToString(" • "), color = KunColors.Ink2, style = MaterialTheme.typography.bodySmall)
                KunPaymentBadge(order.paymentStatus)
            }
            Text(v25Money(order.total), fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun V25Line(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Icon(icon, null, tint = KunColors.Ink3, modifier = Modifier.size(18.dp))
        Text(text, color = KunColors.Ink2, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun V25StatusPill(state: String) {
    val tone = when (state) {
        "pending", "new", "no_answer", "deferred" -> KunColors.Gold
        "cancelled", "returned" -> KunColors.Brick
        else -> KunColors.Pine
    }
    val bg = when (tone) {
        KunColors.Gold -> KunColors.GoldSoft
        KunColors.Brick -> KunColors.BrickSoft
        else -> KunColors.PineSoft
    }
    Surface(color = bg, shape = CircleShape) {
        Text(v25State(state), color = tone, fontWeight = FontWeight.Bold, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp))
    }
}

@Composable
private fun V25Empty(text: String) {
    Surface(color = KunColors.Surface, shape = KunRadius, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 28.dp, horizontal = 18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Outlined.Inbox, null, tint = KunColors.Ink3, modifier = Modifier.size(36.dp))
            Spacer(Modifier.height(8.dp))
            Text(text, color = KunColors.Ink2)
        }
    }
}

@Composable
private fun V25Settings(
    activity: MainActivity,
    snapshot: CommerceSnapshot,
    lastSyncAt: Long,
    storeLabel: String,
    activeStore: MobileStoreOption?,
    onOpenSections: () -> Unit,
    onRefresh: () -> Unit,
    onLogout: () -> Unit
) {
    val context = LocalContext.current
    val roleManager = remember { context.getSystemService(RoleManager::class.java) }
    val callerRole = runCatching { roleManager.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING) && roleManager.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) }.getOrDefault(false)
    val overlay = Settings.canDrawOverlays(context)
    val contacts = context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        KunPageIntro("إعدادات التطبيق", "كل إعدادات التطبيق في مكان واحد")
        V25SettingSection("الحساب والمتجر") {
            V25SettingRow(
                Icons.Outlined.Storefront, "المتجر الحالي",
                if (storeLabel.isBlank()) "غير محدد — اختر المتجر من الرئيسية" else storeLabel,
                trailing = if (storeLabel.isBlank()) "" else "نشط"
            )
            V25SettingDivider()
            V25SettingRow(
                Icons.Outlined.Sync, "مزامنة الآن",
                "آخر مزامنة: ${v25RelativeSync(lastSyncAt)}",
                onClick = onRefresh
            )
            V25SettingDivider()
            V25SettingRow(
                Icons.Outlined.Inventory2, "الطلبات في الفترة",
                "${snapshot.orders.size} طلب • ${MobileDateFilterState.periodLabel}"
            )
            V25SettingDivider()
            V25SettingRow(
                Icons.Outlined.ContactPhone, "Caller ID — كامل",
                "${CustomerCache.count(context)} رقم محفوظ على الجهاز"
            )
        }
        V25SettingSection("الإشعارات") {
            val notifications = if (android.os.Build.VERSION.SDK_INT < 33) true else OrderNotifications.permissionGranted(context)
            V25SettingRow(
                Icons.Outlined.NotificationsActive, "تنبيه الأوردر الجديد",
                if (notifications) "مسموح • يظهر أثناء فتح التطبيق" else "غير مسموح — اضغط للسماح",
                status = notifications,
                onClick = if (notifications) null else ({ activity.maybeRequestOrderNotifications() })
            )
        }
        V25SettingSection("تنبيه صوتي للأوردر الجديد") {
            val notificationsAllowed = if (android.os.Build.VERSION.SDK_INT < 33) true
                else OrderNotifications.permissionGranted(context)
            val monitoring = OrderAlerts.isEnabled(context)
            val (lastAlertAt, lastAlertOk) = OrderAlerts.lastPoll(context)
            V25SettingRow(
                Icons.Outlined.NotificationsActive, "إذن الإشعارات",
                if (notificationsAllowed) "مسموح — صوت الأوردر الجديد هيشتغل"
                else "غير مسموح — من غير الإذن مفيش صوت خالص",
                status = notificationsAllowed,
                onClick = if (notificationsAllowed) null else ({ activity.requestOrderNotifications() })
            )
            V25SettingDivider()
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(11.dp)
            ) {
                Box(
                    Modifier.size(38.dp).background(KunColors.ChromeSoft, RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center
                ) { Icon(Icons.Outlined.Bolt, contentDescription = null, tint = KunColors.Chrome, modifier = Modifier.size(20.dp)) }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text("مراقبة دائمة في الخلفية", color = KunColors.Ink, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        when {
                            monitoring && OrderAlerts.stoppedBySystemAt(context) > 0L ->
                                "أندرويد وقفها — بترجع لوحدها أول ما تفتح التطبيق"
                            monitoring -> "شغالة — صوت فوري حتى لو التطبيق مقفول"
                            else -> "مقفولة — التنبيه ممكن يتأخر لحد ١٥ دقيقة"
                        },
                        color = KunColors.Ink2, style = MaterialTheme.typography.labelSmall, maxLines = 2
                    )
                }
                Switch(
                    checked = monitoring,
                    onCheckedChange = { on ->
                        if (on) {
                            activity.requestOrderNotifications()
                            OrderAlerts.enable(context)
                        } else OrderAlerts.disable(context)
                    }
                )
            }
            V25SettingDivider()
            V25SettingRow(
                Icons.Outlined.VolumeUp, "تجربة الصوت",
                if (activeStore == null) "اختر متجر أولًا من الرئيسية"
                else "إشعار تجريبي بصوت متجر ${activeStore.storeName}",
                onClick = if (activeStore == null) null else ({ OrderNotifications.sendTest(context, activeStore) })
            )
            V25SettingDivider()
            V25SettingRow(
                Icons.Outlined.Tune, "صوت كل متجر",
                "غيّر الصوت أو الاهتزاز من إعدادات Android",
                onClick = {
                    if (activeStore != null) OrderNotifications.openStoreSoundSettings(context, activeStore)
                    else OrderNotifications.openPermissionSettings(context)
                }
            )
            V25SettingDivider()
            V25SettingRow(
                Icons.Outlined.BatterySaver, "إيقاف تحسين البطارية",
                "يمنع Android من تأخير تنبيهات الطلبات",
                onClick = { activity.requestIgnoreBatteryOptimizations() }
            )
            V25SettingDivider()
            V25SettingRow(
                Icons.Outlined.History, "آخر فحص في الخلفية",
                when {
                    lastAlertAt <= 0L -> "لسه محصلش — شغّل المراقبة"
                    lastAlertOk -> "نجح ${v25RelativeSync(lastAlertAt)}"
                    else -> {
                        // Show the real reason the background check failed, not a generic error.
                        val failure = OrderAlerts.lastFailure(context)
                        when (failure?.first) {
                            "AUTH" -> "الجلسة انتهت — افتح التطبيق وسجّل الدخول"
                            "NO_SESSION" -> "مفيش جلسة — افتح التطبيق"
                            "NETWORK" -> "مفيش اتصال بالإنترنت — إعادة المحاولة"
                            "DEVICE_IDLE" -> "الجهاز في وضع الخمول — الفحص بيرجع لما تفتح الشاشة"
                            "SERVER" -> "خطأ من السيرفر ${failure.second} — إعادة المحاولة"
                            "CURSOR_RESET" -> "تم إصلاح مؤشر التنبيهات"
                            else -> "فشل ${v25RelativeSync(lastAlertAt)} — هيعيد المحاولة"
                        }
                    }
                }
            )
            V25SettingDivider()
            // One tap shows the exact reason the background check fails (HTTP code included), so a
            // "connection failed" message never hides a dead session or a server error again.
            val probeScope = rememberCoroutineScope()
            var probeText by remember { mutableStateOf<String?>(null) }
            var probeBusy by remember { mutableStateOf(false) }
            V25SettingRow(
                Icons.Outlined.NetworkCheck, "افحص الاتصال دلوقتي",
                when {
                    probeBusy -> "بيفحص…"
                    probeText != null -> probeText!!
                    else -> "يجرب السيرفر ويقولك السبب بالضبط"
                },
                onClick = if (probeBusy) null else ({
                    probeBusy = true
                    probeText = null
                    probeScope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching { OrderNotifications.pollDetailed(context) }.getOrNull()
                        }
                        probeBusy = false
                        probeText = when {
                            result == null -> "فشل غير متوقع — جرّب تاني"
                            result.ok -> "تمام — السيرفر رد بنجاح (${result.code})"
                            result.outcome == OrderNotifications.PollOutcome.AUTH ->
                                "الجلسة انتهت (${result.code}) — سجّل الدخول من جديد"
                            result.outcome == OrderNotifications.PollOutcome.NO_SESSION ->
                                "مفيش جلسة محفوظة على الجهاز — سجّل الدخول"
                            result.outcome == OrderNotifications.PollOutcome.NETWORK ->
                                "مفيش اتصال بالإنترنت (${result.message.take(30)})"
                            result.outcome == OrderNotifications.PollOutcome.DEVICE_IDLE ->
                                "الجهاز في وضع الخمول دلوقتي — جرّب والشاشة مفتوحة"
                            result.outcome == OrderNotifications.PollOutcome.CURSOR_RESET ->
                                "اتصلح مؤشر التنبيهات — الطلبات هتوصل دلوقتي"
                            else -> "السيرفر رد ${result.code}" +
                                if (result.message.isBlank()) "" else " — ${result.message.take(40)}"
                        }
                    }
                })
            )
        }
        V25SettingSection("خدمة العملاء") {
            val cs = CsBoardMetrics.snapshot(context)
            V25SettingRow(
                Icons.Outlined.Storage, "البيانات المحفوظة على الجهاز",
                when {
                    cs.openAt <= 0L -> "لسه محصلش فتح — أول فتح هيقيس"
                    else -> buildString {
                        append("فتح من الكاش في ${cs.openMs} مللي • ${cs.openRows} طلب • ")
                        append("${cs.openBytes / 1024} كيلو")
                        append(" • عمرها ${v25RelativeSync(cs.openAt - cs.openAgeMs)}")
                    }
                }
            )
            V25SettingDivider()
            V25SettingRow(
                Icons.Outlined.Sync, "تحديث الشاشة من السيرفر",
                if (cs.netAt <= 0L) "لسه محصلش — افتح خدمة العملاء مرة"
                else "${cs.netMs} مللي • ${cs.netRows} طلب • ${v25RelativeSync(cs.netAt)}"
            )
            V25SettingDivider()
            V25SettingRow(
                Icons.Outlined.CloudSync, "تحديث في الخلفية والتطبيق مقفول",
                if (cs.backgroundAt <= 0L) "لسه محصلش — شغّل المراقبة"
                else buildString {
                    append(if (cs.backgroundOk) "نجح" else "فشل")
                    append(" ${v25RelativeSync(cs.backgroundAt)}")
                    if (cs.backgroundMs >= 0) append(" • ${cs.backgroundMs} مللي")
                    append(" • ${cs.backgroundCount} مرة")
                }
            )
        }
        V25SettingSection("Caller ID") {
            V25SettingRow(
                Icons.Outlined.ContactPhone, "دور Caller ID",
                if (callerRole) "مفعّل" else "غير مفعّل — اضغط للتفعيل",
                status = callerRole,
                onClick = if (callerRole) null else ({ activity.requestCallerRole() })
            )
            V25SettingDivider()
            V25SettingRow(
                Icons.Outlined.Layers, "الظهور فوق التطبيقات",
                if (overlay) "مفعّل" else "غير مسموح — اضغط للسماح",
                status = overlay,
                onClick = if (overlay) null else ({ activity.requestOverlayPermission() })
            )
            V25SettingDivider()
            V25SettingRow(
                Icons.Outlined.Contacts, "جهات الاتصال",
                if (contacts) "مسموحة" else "غير مسموحة — اضغط للسماح",
                status = contacts,
                onClick = if (contacts) null else ({ activity.requestContactsPermission() })
            )
        }
        V25SettingSection("الطباعة وأقسام التطبيق") {
            V25SettingRow(
                Icons.Outlined.GridView, "الطباعة والشحن والمالية والمخزون",
                "كل أقسام التطبيق في قائمة واحدة",
                onClick = onOpenSections
            )
        }
        V25SettingSection("التحديثات وعن التطبيق") {
            V25SettingRow(
                Icons.Outlined.SystemUpdate, "فحص التحديثات",
                "الإصدار الحالي ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) • Native",
                onClick = { AppUpdateManager.checkForUpdate(activity) }
            )
        }
        OutlinedButton(
            onClick = onLogout,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = KunColors.Brick)
        ) {
            Icon(Icons.Outlined.Logout, null)
            Spacer(Modifier.width(7.dp))
            Text("تسجيل الخروج")
        }
        Text("تسجيل الخروج يمسح بيانات المتجر المحفوظة على الجهاز فقط.",
            color = KunColors.Ink3, style = MaterialTheme.typography.labelSmall)
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun V25SettingSection(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            title, style = MaterialTheme.typography.titleMedium, color = KunColors.Ink2,
            fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 4.dp)
        )
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = KunRadius,
            colors = CardDefaults.cardColors(containerColor = KunColors.Surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
        ) {
            Column(Modifier.fillMaxWidth()) { content() }
        }
    }
}

@Composable
private fun V25SettingDivider() {
    HorizontalDivider(color = KunColors.Surface2, thickness = 1.dp)
}

@Composable
private fun V25SettingRow(
    icon: ImageVector,
    title: String,
    detail: String,
    status: Boolean? = null,
    trailing: String = "",
    onClick: (() -> Unit)? = null
) {
    Row(
        Modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp)
    ) {
        Box(
            Modifier.size(38.dp).background(KunColors.ChromeSoft, RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = null, tint = KunColors.Chrome, modifier = Modifier.size(20.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, color = KunColors.Ink, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, color = KunColors.Ink2, style = MaterialTheme.typography.labelSmall,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        when {
            status == true -> Icon(Icons.Outlined.CheckCircle, contentDescription = "مفعّل",
                tint = KunColors.Pine, modifier = Modifier.size(20.dp))
            status == false -> Icon(Icons.Outlined.ErrorOutline, contentDescription = "غير مفعّل",
                tint = KunColors.Gold, modifier = Modifier.size(20.dp))
            trailing.isNotBlank() -> Text(trailing, color = KunColors.Ink3,
                style = MaterialTheme.typography.labelMedium, maxLines = 1)
            onClick != null -> Icon(Icons.Outlined.ChevronLeft, contentDescription = null,
                tint = KunColors.Ink3, modifier = Modifier.size(20.dp))
        }
    }
}

private fun v25RecentCallAt(order: CsOrderUi, now: Long): Long {
    for (index in order.contactLog.length() - 1 downTo 0) {
        val event = order.contactLog.optJSONObject(index) ?: continue
        if (event.optString("type") != "contact" || event.optString("intent") != "call") continue
        val at = runCatching { Instant.parse(event.optString("at")).toEpochMilli() }.getOrNull() ?: continue
        return if (now - at in 0..V25_CONTACT_WINDOW_MS) at else 0L
    }
    return 0L
}

private fun v25Dial(context: android.content.Context, phone: String) {
    val clean = phone.trim()
    if (clean.isBlank()) return
    runCatching { context.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(clean)}"))) }
        .onFailure { Toast.makeText(context, "تعذر فتح الاتصال", Toast.LENGTH_SHORT).show() }
}

private fun v25WhatsApp(context: android.content.Context, phone: String) {
    var digits = phone.filter { it.isDigit() }
    if (digits.startsWith("0020")) digits = digits.drop(2)
    if (digits.startsWith("0") && digits.length == 11) digits = "20${digits.drop(1)}"
    if (digits.isBlank()) return
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$digits"))) }
        .onFailure { Toast.makeText(context, "تعذر فتح واتساب", Toast.LENGTH_SHORT).show() }
}

private fun v25VisibleOrderRef(ref: String, source: String): String {
    // The full Easy Orders identifier remains available for API and search.
    if (source.contains("easy", ignoreCase = true) || ref.contains("easyorders", ignoreCase = true) || ref.length > 28) return ""
    return ref
}

private fun v25State(state: String): String = when (state) {
    "pending", "new" -> "في انتظار التأكيد"
    "no_answer" -> "العميل لا يرد"
    "confirmed" -> "تم التأكيد"
    "preparing" -> "التجهيز"
    "shipping", "in_shipping", "shipped" -> "جاري الشحن"
    "signed" -> "تم التسليم"
    "collected" -> "تم التحصيل"
    "returned" -> "مرتجع"
    "cancelled" -> "ملغي"
    "deferred" -> "مؤجل"
    else -> state.ifBlank { "بدون حالة" }
}

private fun v25Money(value: Double): String {
    // Latin digits, thousands separators and no decimals; a negative amount keeps a
    // real minus sign isolated so RTL text does not push it to the end of the number.
    val rounded = Math.round(value)
    val digits = NumberFormat.getIntegerInstance(Locale.US).format(kotlin.math.abs(rounded))
    return if (rounded < 0) "\u2066\u2212$digits\u2069 ج.م" else "$digits ج.م"
}

private fun v25Clock(epochMillis: Long): String =
    java.text.SimpleDateFormat("HH:mm", Locale.US).format(java.util.Date(epochMillis))

private fun v25RelativeSync(value: Long): String {
    if (value <= 0L) return "لم تتم بعد"
    val seconds = ((System.currentTimeMillis() - value) / 1000L).coerceAtLeast(0L)
    return when {
        seconds < 10 -> "الآن"
        seconds < 60 -> "منذ $seconds ثانية"
        seconds < 3600 -> "منذ ${seconds / 60} دقيقة"
        else -> "منذ ${seconds / 3600} ساعة"
    }
}
