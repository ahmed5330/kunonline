package com.kunonline.callerid

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Kun Online Android v2.8.3 shell.
 * Keeps the fast native daily workflow and exposes the selected client modules as native Android screens.
 * Native Printing still calls the governed Kun Online/J&T server workflow for Create Order and official labels.
 */
@Composable
fun KunNativeAppV26(activity: MainActivity) {
    val context = LocalContext.current
    // Seed reactive session state once from encrypted store, then observe StateFlow with zero Keystore polling.
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { KunApi.hasSession(context) }
    }
    val hasSession by KunApi.sessionActive.collectAsState()
    var showAddOrder by remember { mutableStateOf(false) }
    var showCollaboration by remember { mutableStateOf(false) }
    var showSystemSections by remember { mutableStateOf(false) }
    var homeRequest by remember { mutableIntStateOf(0) }
    var settingsRequest by remember { mutableIntStateOf(0) }

    LaunchedEffect(hasSession) {
        if (!hasSession) {
            showAddOrder = false
            showCollaboration = false
            showSystemSections = false
        } else {
            activity.maybeRequestOrderNotifications()
            // Login or restore: resume the background alert monitor if the user enabled it.
            OrderAlerts.resumeIfEnabled(context)
        }
    }

    // Avoid redundant alert polling while the dedicated foreground OrderAlertService is already polling every 20s.
    ForegroundPolling(
        key = "new-order-alerts",
        enabled = hasSession && !OrderAlerts.isEnabled(context),
        intervalMillis = 30_000L
    ) {
        withContext(Dispatchers.IO) { OrderNotifications.poll(context) }
    }

    // The shell must use the app palette: a bare MaterialTheme made the add
    // button render in Material purple over the home cards.
    KunTheme {
        Box {
            KunNativeAppV25(
                activity = activity,
                onOpenCollaboration = { showCollaboration = true },
                onOpenSystemSections = { showSystemSections = true },
                homeRequest = homeRequest,
                settingsRequest = settingsRequest
            )

            if (hasSession && !showAddOrder && !showCollaboration && !showSystemSections) {
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 12.dp, bottom = 86.dp)
                        .zIndex(20f),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Button(
                        onClick = { showAddOrder = true },
                        modifier = Modifier.height(46.dp),
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(23.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 0.dp)
                    ) {
                        Icon(Icons.Outlined.Add, contentDescription = null)
                        Text("إضافة")
                    }
                }
            }

            if (showAddOrder) {
                JntAddOrderDialog(
                    onDismiss = { showAddOrder = false },
                    onCreated = {
                        showAddOrder = false
                        MobileDateFilterState.requestRefresh()
                        Toast.makeText(context, "تم إنشاء الأوردر وجاري مزامنته الآن", Toast.LENGTH_SHORT).show()
                    }
                )
            }

            if (showCollaboration) {
                MobileCollaborationDialog(
                    onDismiss = { showCollaboration = false },
                    onHome = {
                        showCollaboration = false
                        homeRequest++
                    }
                )
            }

            if (showSystemSections) {
                MobileSystemSectionsDialog(
                    onOpenSettings = {
                        showSystemSections = false
                        settingsRequest++
                    },
                    onDismiss = { showSystemSections = false },
                    onHome = {
                        showSystemSections = false
                        homeRequest++
                    }
                )
            }

            // Opening a notification reviews its exact store-scoped order,
            // regardless of the dashboard's current store or date filter.
            if (hasSession) {
                activity.notificationOrderTarget?.let { target ->
                    key(target) {
                        GlobalOrderSearchDialog(
                            onDismiss = { activity.clearNotificationOrderTarget() },
                            onHome = {
                                activity.clearNotificationOrderTarget()
                                homeRequest++
                            },
                            initialQuery = target.orderId,
                            initialOrderId = target.orderId,
                            initialClientId = target.clientId,
                            initialStoreId = target.storeId
                        )
                    }
                }
            }
        }
    }
}
