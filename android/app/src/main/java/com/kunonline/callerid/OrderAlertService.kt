package com.kunonline.callerid

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Persisted state for the background order-alert monitor. */
object OrderAlerts {
    private const val PREFS = "kun_order_alert_service"
    private const val KEY_ENABLED = "background_enabled"
    private const val KEY_LAST_AT = "last_poll_at"
    private const val KEY_LAST_OK = "last_poll_ok"
    private const val KEY_STOPPED_AT = "stopped_at"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** True when the user asked for instant alerts while the app is closed. */
    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    internal fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    internal fun recordPoll(context: Context, ok: Boolean) {
        prefs(context).edit()
            .putLong(KEY_LAST_AT, System.currentTimeMillis())
            .putBoolean(KEY_LAST_OK, ok)
            .apply()
    }

    /** Epoch millis of the last background check and whether it reached the server. */
    fun lastPoll(context: Context): Pair<Long, Boolean> {
        val store = prefs(context)
        return store.getLong(KEY_LAST_AT, 0L) to store.getBoolean(KEY_LAST_OK, false)
    }

    /** Android stopped the monitor (foreground-service time limit or a task kill). */
    internal fun markStoppedBySystem(context: Context) {
        prefs(context).edit().putLong(KEY_STOPPED_AT, System.currentTimeMillis()).apply()
    }

    internal fun stoppedBySystemAt(context: Context): Long = prefs(context).getLong(KEY_STOPPED_AT, 0L)

    internal fun clearStoppedBySystem(context: Context) {
        prefs(context).edit().remove(KEY_STOPPED_AT).apply()
    }

    fun enable(context: Context) {
        setEnabled(context, true)
        OrderAlertService.start(context)
    }

    fun disable(context: Context) {
        setEnabled(context, false)
        OrderAlertService.stop(context)
    }

    /** Called on app start, after login and after a reboot: resume only what the user enabled. */
    fun resumeIfEnabled(context: Context) {
        if (isEnabled(context) && KunApi.hasSession(context)) OrderAlertService.start(context)
    }
}

/**
 * Keeps the authenticated new-order feed alive while the app is closed.
 *
 * Android only runs periodic JobScheduler work about every 15 minutes (and later in Doze), so the
 * old 15-minute job could stay silent for a long time. This foreground service polls the same
 * authorised feed every [POLL_INTERVAL_MS] and lets [OrderNotifications] raise the normal per-store
 * notification (its own high-importance channel with sound). The service notification itself is
 * silent: the sound always comes from the store channel the user controls in Android settings.
 */
class OrderAlertService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null
    private var lastNotifiedAt = 0L
    private var lastNotifiedOk = true

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        OrderAlerts.clearStoppedBySystem(this)
        createChannel()
        startForegroundCompat(buildNotification(lastPollText()))
        loop = scope.launch {
            while (isActive) {
                if (!KunApi.hasSession(applicationContext)) {
                    OrderAlerts.setEnabled(applicationContext, false)
                    stopSelf()
                    return@launch
                }
                val ok = runCatching { OrderNotifications.poll(applicationContext) }.getOrDefault(false)
                OrderAlerts.recordPoll(applicationContext, ok)
                // The monitor line is refreshed at most every five minutes: rewriting it on every
                // poll would keep buzzing the notification shade for no reason.
                val now = System.currentTimeMillis()
                if (ok != lastNotifiedOk || now - lastNotifiedAt > 5 * 60_000L) {
                    lastNotifiedAt = now
                    lastNotifiedOk = ok
                    notifyForeground(buildNotification(lastPollText()))
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            OrderAlerts.setEnabled(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!OrderAlerts.isEnabled(this) || !KunApi.hasSession(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundCompat(buildNotification(lastPollText()))
        return START_STICKY
    }

    override fun onDestroy() {
        loop?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Android 15 can time-limit foreground service types (dataSync/mediaProcessing get six hours
     * per 24h and are then stopped through this callback). The monitor runs as `specialUse`, which
     * has no such cap, but a clean stop here means the platform can never kill the app for it.
     */
    override fun onTimeout(startId: Int) {
        OrderAlerts.markStoppedBySystem(this)
        loop?.cancel()
        stopSelf()
    }

    private fun lastPollText(): String {
        val (at, ok) = OrderAlerts.lastPoll(this)
        if (at <= 0L) return "جاري أول فحص للطلبات…"
        val time = SimpleDateFormat("HH:mm", Locale.US).format(Date(at))
        return if (ok) "آخر فحص $time — الطلبات بتوصل بالصوت" else "آخر فحص $time — تعذر الاتصال، بيتم إعادة المحاولة"
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "مراقبة الطلبات الجديدة", NotificationManager.IMPORTANCE_LOW).apply {
                description = "إشعار ثابت بيقول إن مراقبة الطلبات شغالة. صوت الطلب نفسه بيجي من قناة المتجر."
                setShowBadge(false)
            }
        )
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 2,
            Intent(this, OrderAlertService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("تنبيهات كن أونلاين شغالة")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .addAction(0, "إيقاف التنبيهات", stop)
            .build()
    }

    private fun startForegroundCompat(notification: Notification) {
        // `specialUse` has no 6-hour/24h cap (only dataSync and mediaProcessing do), so the
        // monitor keeps running while the app is closed. dataSync stays declared for older devices.
        when {
            Build.VERSION.SDK_INT >= 34 ->
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            Build.VERSION.SDK_INT >= 29 ->
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else -> startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun notifyForeground(notification: Notification) {
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        internal const val POLL_INTERVAL_MS = 20_000L
        private const val CHANNEL_ID = "kun_order_alert_service"
        private const val NOTIFICATION_ID = 41207
        private const val ACTION_STOP = "com.kunonline.callerid.STOP_ORDER_ALERTS"

        /** Starts the monitor. Only the UI and the boot receiver call this. */
        fun start(context: Context) {
            val app = context.applicationContext
            if (!KunApi.hasSession(app)) return
            runCatching {
                ContextCompat.startForegroundService(
                    app, Intent(app, OrderAlertService::class.java)
                )
            }
        }

        fun stop(context: Context) {
            val app = context.applicationContext
            runCatching { app.stopService(Intent(app, OrderAlertService::class.java)) }
        }
    }
}
