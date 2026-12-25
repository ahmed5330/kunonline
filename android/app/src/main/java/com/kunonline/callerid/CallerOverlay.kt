package com.kunonline.callerid

import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread

object CallerOverlay {
    private var currentView: View? = null
    private var currentManager: WindowManager? = null
    private var privacyReceiver: BroadcastReceiver? = null
    private var privacyReceiverContext: Context? = null
    @Volatile private var activeCallToken: String = ""
    @Volatile private var dismissedCallToken: String = ""
    private val handler = Handler(Looper.getMainLooper())
    private const val FALLBACK_CHANNEL_ID = "kun_caller_fallback"
    private const val FALLBACK_NOTIFICATION_ID = 41209
    private val LOCKED_DECISION_STATES = setOf("shipped", "signed", "collected", "cancelled", "returned")

    private const val CHROME = 0xFF15599B.toInt()
    private const val PINE = 0xFF16A773.toInt()
    private const val INK = 0xFF183653.toInt()
    private const val INK2 = 0xFF597088.toInt()
    private const val LINE = 0xFFE2EAF3.toInt()
    private const val SURFACE = 0xFFFFFFFF.toInt()
    private const val SURFACE2 = 0xFFF3F7FB.toInt()

    private fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Float, context: Context, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusDp * context.resources.displayMetrics.density
            strokeColor?.let { setStroke(context.dp(1), it) }
        }

    private fun stateText(state: String?): String = when (state) {
        "pending" -> "جاري التأكيد"
        "no_answer" -> "العميل لا يرد"
        "confirmed" -> "تم تأكيد الطلب"
        "preparing" -> "التجهيز والتغليف"
        "shipped" -> "جاري الشحن"
        "signed" -> "تم التسليم — تحصيل منتظر"
        "collected" -> "تم التحصيل"
        "returned" -> "مرتجع"
        "cancelled" -> "ملغي"
        "deferred" -> "مؤجل"
        else -> state.orEmpty()
    }

    private fun showFallbackNotification(app: Context, customer: CallerCustomer, incoming: Boolean) {
        if (!OrderNotifications.permissionGranted(app)) return
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(FALLBACK_CHANNEL_ID, "بطاقة المتصل (بدون إذن الظهور)", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "إشعار سريع لفتح بطاقة العميل عند عدم تفعيل إذن الظهور فوق التطبيقات."
            }
        )
        val openIntent = Intent(app, CallerCardActivity::class.java).apply {
            putExtra("phone", customer.phone)
            putExtra("incoming", incoming)
            putExtra("kun_caller_payload", CallerPayload.encode(customer))
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pi = PendingIntent.getActivity(
            app, (customer.phone + ":" + customer.orderId).hashCode().and(0x7fffffff), openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val title = (if (incoming) "مكالمة واردة • " else "مكالمة صادرة • ") + customer.name.ifBlank { "عميل كن أونلاين" }
        val text = listOfNotNull(customer.product, customer.total?.let { callerPriceText(it) }, customer.gov).joinToString(" · ")
        val notif = NotificationCompat.Builder(app, FALLBACK_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle(title)
            .setContentText(text.ifBlank { "اضغط لفتح بطاقة العميل والطلب" })
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { manager.notify(FALLBACK_NOTIFICATION_ID, notif) }
    }

    fun show(context: Context, customer: CallerCustomer, incoming: Boolean, callToken: String = "", onlyIfNotDismissed: Boolean = false) {
        val app = context.applicationContext
        handler.post {
            if (onlyIfNotDismissed && callToken.isNotBlank() && dismissedCallToken == callToken) {
                return@post
            }
            if (!Settings.canDrawOverlays(app)) {
                // On Android 10-15 background activity starts are blocked by BAL restrictions;
                // post a high-priority notification instead so the agent can tap straight into CallerCardActivity.
                showFallbackNotification(app, customer, incoming)
                return@post
            }
            dismissInternal(markDismissed = false)
            activeCallToken = callToken
            val locked = (app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
            val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager

            val card = LinearLayout(app).apply {
                orientation = LinearLayout.VERTICAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
                background = rounded(SURFACE, 22f, app, LINE)
                elevation = app.dp(12).toFloat()
                clipToOutline = true
            }

            val header = LinearLayout(app).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(app.dp(14), app.dp(9), app.dp(14), app.dp(9))
                background = rounded(0xFF123A62.toInt(), 20f, app)
            }
            val headerText = LinearLayout(app).apply { orientation = LinearLayout.VERTICAL }
            headerText.addView(TextView(app).apply {
                text = if (incoming) "مكالمة واردة" else "مكالمة صادرة"
                textSize = 11f
                setTextColor(Color.WHITE)
                alpha = .75f
            })
            headerText.addView(TextView(app).apply {
                text = if (locked) "عميل كن أونلاين" else customer.name.ifBlank { "عميل كن أونلاين" }
                textSize = 19f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(Color.WHITE)
                setPadding(0, app.dp(1), 0, 0)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            header.addView(headerText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            // The amount is the one number staff ask for first: it belongs next to the name.
            val priceView = TextView(app).apply {
                text = callerPriceText(customer.total)
                textSize = 18f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            }
            if (!locked) {
                val priceBox = LinearLayout(app).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(app.dp(10), app.dp(4), app.dp(10), app.dp(4))
                    background = rounded(0xFF1E4E7A.toInt(), 12f, app)
                }
                priceBox.addView(TextView(app).apply {
                    text = "الإجمالي"
                    textSize = 9.5f
                    setTextColor(0xFFC9DFF3.toInt())
                    gravity = Gravity.CENTER
                })
                priceBox.addView(priceView)
                header.addView(priceBox)
            }
            card.addView(header)

            val body = LinearLayout(app).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(app.dp(14), app.dp(8), app.dp(14), app.dp(2))
            }
            fun line(textValue: String, size: Float = 13f, color: Int = INK2, bold: Boolean = false, maxLines: Int = 0) {
                if (textValue.isBlank()) return
                body.addView(TextView(app).apply {
                    text = textValue
                    textSize = size
                    setTextColor(color)
                    if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setPadding(0, app.dp(2), 0, app.dp(2))
                    if (maxLines > 0) {
                        this.maxLines = maxLines
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }
                })
            }
            fun addChip(parent: LinearLayout, label: String, chipFill: Int, foreground: Int) {
                if (label.isBlank()) return
                parent.addView(TextView(app).apply {
                    text = label
                    textSize = 11.5f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(foreground)
                    setPadding(app.dp(8), app.dp(3), app.dp(8), app.dp(3))
                    background = rounded(chipFill, 9f, app)
                }, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, app.dp(6), 0) })
            }
            val paymentHost = LinearLayout(app).apply { orientation = LinearLayout.VERTICAL }
            fun displayPayment(status: String?) {
                paymentHost.removeAllViews()
                val label = when (status) {
                    "paid" -> "✓ مدفوع بالكامل"
                    "refunded" -> "↩ تم رد المبلغ"
                    else -> return
                }
                paymentHost.addView(TextView(app).apply {
                    text = label
                    textSize = 12.5f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(if (status == "paid") 0xFF13774C.toInt() else 0xFF9F3341.toInt())
                    setPadding(app.dp(8), app.dp(4), app.dp(8), app.dp(4))
                    background = rounded(if (status == "paid") 0xFFE6F8ED.toInt() else 0xFFFCECEF.toInt(), 9f, app)
                })
            }
            if (!locked) {
                if (!locked) line(customer.phone, 13f, INK, true)
                val reference = callerDisplayRef(customer.orderRef)
                val orderBits = listOfNotNull(
                    reference.takeIf { it.isNotBlank() }?.let { "طلب $it" },
                    stateText(customer.status).takeIf { it.isNotBlank() }
                ).joinToString(" • ")
                if (!locked) line(orderBits, 12.5f, CHROME, true)
                if (customer.storeName.isNotBlank()) {
                    val chips = LinearLayout(app).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, app.dp(1), 0, app.dp(4))
                    }
                    addChip(chips, customer.storeName, 0xFFEAF1F8.toInt(), INK2)
                    body.addView(chips)
                }
                displayPayment(customer.paymentStatus)
                body.addView(paymentHost)
                line(callerCompactAddress(customer.gov, customer.address), 12.5f, INK2, maxLines = 2)
                customer.note?.takeIf { it.isNotBlank() }?.let { line("ملاحظة: $it", 12f, INK2, maxLines = 2) }
                line(
                    callerPreviousOrdersText(customer.previousOrders), 12f,
                    if (customer.previousOrders > 0) CHROME else INK2, true
                )
            }
            // The cached product line covers the seconds before the authorised
            // detail read lands; it is hidden once the itemised list is rendered.
            val productLine = TextView(app).apply {
                text = customer.product.orEmpty()
                textSize = 12.5f
                setTextColor(INK)
                setPadding(0, app.dp(2), 0, app.dp(2))
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                visibility = if (!locked && customer.product.isNullOrBlank()) View.GONE else View.VISIBLE
            }
            if (!locked) body.addView(productLine)
            val detailsHost = LinearLayout(app).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, app.dp(4), 0, app.dp(4))
            }
            if (!locked && !customer.orderId.isNullOrBlank()) {
                // Keep the initial card responsive; product lines appear when available.
                body.addView(detailsHost)
            }
            val bodyScroll = ScrollView(app).apply {
                isFillViewport = false
                addView(body)
            }
            card.addView(bodyScroll, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))

            val actions = LinearLayout(app).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(app.dp(10), app.dp(2), app.dp(10), app.dp(9))
            }
            fun actionButton(label: String, fill: Int, textColor: Int, heightDp: Int = 44, textSizeSp: Float = 11.5f): Button =
                Button(app).apply {
                    // One line per button, identical height and type size, so the
                    // action row reads as one control strip instead of a ragged stack.
                    text = label.replace('\n', ' ')
                    isAllCaps = false
                    setTextColor(textColor)
                    textSize = textSizeSp
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    minHeight = app.dp(heightDp)
                    minimumHeight = app.dp(heightDp)
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(app.dp(3), 0, app.dp(3), 0)
                    backgroundTintList = ColorStateList.valueOf(fill)
                }
            fun weighted(button: Button, weight: Float, heightDp: Int): LinearLayout.LayoutParams =
                LinearLayout.LayoutParams(0, app.dp(heightDp), weight).apply {
                    setMargins(app.dp(2), 0, app.dp(2), 0)
                }
            val decisionButtons = mutableListOf<Button>()
            fun setDecisionsEnabled(enabled: Boolean) {
                decisionButtons.forEach { it.isEnabled = enabled }
            }
            fun decision(orderId: String, target: String) {
                if (decisionButtons.any { !it.isEnabled }) return
                if (target == "cancelled") {
                    dismiss()
                    runCatching {
                        app.startActivity(Intent(app, CallerCardActivity::class.java).apply {
                            putExtra("phone", customer.phone)
                            putExtra("incoming", incoming)
                            putExtra("kun_caller_payload", CallerPayload.encode(customer))
                            putExtra("start_cancel", true)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        })
                    }.onFailure {
                        Toast.makeText(app, "تعذر فتح سبب الإلغاء", Toast.LENGTH_LONG).show()
                    }
                    return
                }
                setDecisionsEnabled(false)
                thread(name = "kun-call-decision") {
                    val result = KunCustomerServiceApi.updateState(
                        app, orderId, target,
                        selectedClientId = customer.clientId,
                        selectedStoreId = customer.storeId
                    )
                    handler.post {
                        Toast.makeText(app, if (result.ok) {
                            when (target) {
                                "confirmed" -> "تم تأكيد الأوردر"
                                "cancelled" -> "تم إلغاء الأوردر بواسطة العميل"
                                else -> "تم نقل الأوردر إلى العميل لا يرد"
                            }
                        } else result.message, Toast.LENGTH_LONG).show()
                        if (result.ok) dismiss() else setDecisionsEnabled(true)
                    }
                }
            }
            val canQuickDecide = customer.status.orEmpty().lowercase() !in LOCKED_DECISION_STATES
            if (!locked && canQuickDecide) {
                customer.orderId?.takeIf { it.isNotBlank() }?.let { orderId ->
                    val primary = LinearLayout(app).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER
                    }
                    val confirmed = actionButton("تم\nالتأكيد", PINE, Color.WHITE).apply {
                        setOnClickListener { decision(orderId, "confirmed") }
                    }
                    val noAnswer = actionButton("العميل\nلا يرد", 0xFFE9A21F.toInt(), Color.WHITE).apply {
                        setOnClickListener { decision(orderId, "no_answer") }
                    }
                    val cancelled = actionButton("العميل\nلغى", 0xFFDD5364.toInt(), Color.WHITE).apply {
                        setOnClickListener { decision(orderId, "cancelled") }
                    }
                    decisionButtons += listOf(confirmed, noAnswer, cancelled)
                    primary.addView(confirmed, weighted(confirmed, 1.15f, 44))
                    primary.addView(noAnswer, weighted(noAnswer, 1f, 44))
                    primary.addView(cancelled, weighted(cancelled, 1f, 44))
                    actions.addView(primary)
                }
            }
            val secondary = LinearLayout(app).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(0, app.dp(5), 0, 0)
            }
            if (!locked) {
                customer.orderId?.takeIf { it.isNotBlank() }?.let { orderId ->
                    val edit = actionButton("تعديل بيانات\nالشحن J&T", SURFACE2, CHROME, 40, 10.5f).apply {
                        setOnClickListener {
                            dismiss()
                            runCatching {
                                app.startActivity(Intent(app, CallerJntOrderEditActivity::class.java).apply {
                                    putExtra(CallerJntOrderEditActivity.EXTRA_ORDER_ID, orderId)
                                    putExtra(CallerJntOrderEditActivity.EXTRA_CLIENT_ID, customer.clientId)
                                    putExtra(CallerJntOrderEditActivity.EXTRA_STORE_ID, customer.storeId)
                                    putExtra(CallerJntOrderEditActivity.EXTRA_SHIPPING_ONLY, true)
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                })
                            }.onFailure { Toast.makeText(app, "تعذر فتح بيانات J&T", Toast.LENGTH_SHORT).show() }
                        }
                    }
                    secondary.addView(edit, weighted(edit, 1.45f, 40))
                    val notes = actionButton("الملاحظات", SURFACE2, INK, 40, 10.5f).apply {
                        setOnClickListener {
                            dismiss()
                            runCatching {
                                app.startActivity(Intent(app, CallerCardActivity::class.java).apply {
                                    putExtra("phone", customer.phone)
                                    putExtra("incoming", incoming)
                                    putExtra("kun_caller_payload", CallerPayload.encode(customer))
                                    putExtra("start_note", true)
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                })
                            }.onFailure { Log.w("KunCallerOverlay", "Cannot open order notes", it) }
                        }
                    }
                    secondary.addView(notes, weighted(notes, 1f, 40))
                }
                val open = actionButton("فتح التطبيق", SURFACE2, INK, 40, 10.5f).apply {
                    setOnClickListener {
                        dismiss()
                        runCatching {
                            app.startActivity(Intent(app, MainActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                            })
                        }
                    }
                }
                secondary.addView(open, weighted(open, 1f, 40))
            }
            val close = actionButton("إغلاق", SURFACE2, INK2, 40, 10.5f).apply {
                setOnClickListener { dismiss() }
            }
            secondary.addView(close, weighted(close, 0.8f, 40))
            actions.addView(secondary)
            card.addView(actions)

            val maxWidth = app.resources.displayMetrics.widthPixels - app.dp(24)
            // Limit the entire window, including buttons and header, to half the display.
            val halfScreen = (app.resources.displayMetrics.heightPixels / 2).coerceAtLeast(1)
            // The reviewed card keeps about a third of the screen and grows only
            // when the product list needs it: no fixed-height gap above the buttons.
            val maxHeight = (halfScreen * 4 / 5).coerceAtLeast(app.dp(260))
            val params = WindowManager.LayoutParams(
                maxWidth,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = app.dp(30)
            }
            runCatching {
                wm.addView(card, params)
                currentView = card
                currentManager = wm
                // Cap only the scrollable body once the card really is taller than the
                // design height; a short card keeps its buttons right under the products.
                card.post {
                    if (currentView !== card) return@post
                    if (card.height > maxHeight) {
                        val fixedHeight = card.height - bodyScroll.height
                        val allowed = (maxHeight - fixedHeight).coerceAtLeast(app.dp(88))
                        bodyScroll.layoutParams = (bodyScroll.layoutParams as LinearLayout.LayoutParams).apply {
                            height = allowed
                        }
                        card.requestLayout()
                    }
                }
                // Never leave visible customer/order details after the device locks.
                // The overlay is recreated on the next eligible call, not on unlock.
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        handler.post {
                            if (currentView !== card) return@post
                            when (intent?.action) {
                                Intent.ACTION_SCREEN_OFF -> card.visibility = View.INVISIBLE
                                Intent.ACTION_SCREEN_ON -> {
                                    val isLocked = (app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
                                    if (isLocked) dismiss() else card.visibility = View.VISIBLE
                                }
                            }
                        }
                    }
                }
                runCatching {
                    val filter = IntentFilter().apply {
                        addAction(Intent.ACTION_SCREEN_OFF)
                        addAction(Intent.ACTION_SCREEN_ON)
                    }
                    ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                    privacyReceiver = receiver
                    privacyReceiverContext = app
                }.onFailure {
                    Log.w("KunCallerOverlay", "Unable to protect overlay on screen-off", it)
                    dismiss()
                }
                if (!locked && !customer.orderId.isNullOrBlank()) {
                    thread(name = "kun-caller-order-details") {
                        val result = KunCustomerServiceApi.fetchOrderDetails(app, customer.orderId,
                            selectedClientId = customer.clientId, selectedStoreId = customer.storeId)
                        handler.post {
                            val stillUnlocked = !(app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
                            if (currentView === card && stillUnlocked) {
                                if (result.ok) {
                                    val latestPayment = result.data.optJSONObject("order")?.optString("paymentStatus")
                                    if (!latestPayment.isNullOrBlank()) displayPayment(latestPayment)
                                    // The cached snapshot can lack the amount; the authorised
                                    // order read fills it without delaying the first paint.
                                    val summary = result.data.optJSONObject("summary")
                                    val liveTotal = if (summary != null && summary.has("total") && !summary.isNull("total"))
                                        summary.optDouble("total", 0.0) else 0.0
                                    if (liveTotal > 0 && (customer.total == null || customer.total <= 0)) {
                                        priceView.text = callerPriceText(liveTotal)
                                    }
                                    renderCallerProductSummary(app, detailsHost, result.data)
                                    if (detailsHost.childCount > 0) productLine.visibility = View.GONE
                                } else Log.w("KunCallerOverlay", "Order product summary unavailable: ${result.message}")
                            }
                        }
                    }
                }
            }
        }
    }

    fun dismiss() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dismissInternal(markDismissed = true)
        } else {
            handler.post { dismissInternal(markDismissed = true) }
        }
    }

    private fun dismissInternal(markDismissed: Boolean) {
        if (markDismissed && activeCallToken.isNotBlank()) {
            dismissedCallToken = activeCallToken
        }
        activeCallToken = ""
        val receiver = privacyReceiver
        val receiverContext = privacyReceiverContext
        privacyReceiver = null
        privacyReceiverContext = null
        if (receiver != null && receiverContext != null) {
            runCatching { receiverContext.unregisterReceiver(receiver) }
        }
        val view = currentView
        if (view != null) runCatching { currentManager?.removeView(view) }
        currentView = null
        currentManager = null
    }
}
