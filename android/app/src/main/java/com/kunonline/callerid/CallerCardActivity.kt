package com.kunonline.callerid

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

class CallerCardActivity : Activity() {
    private var openedWhileLocked = false

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && openedWhileLocked &&
            !(getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked) {
            openedWhileLocked = false
            recreate() // Reveal authorized order actions only after an actual unlock.
        }
    }

    private val chrome = 0xFF0E5095.toInt()
    private val pine = 0xFF3F8F2B.toInt()
    private val ink = 0xFF12212B.toInt()
    private val ink2 = 0xFF3D5563.toInt()
    private val ground = 0xFFE9EFEC.toInt()
    private val surface = 0xFFFFFFFF.toInt()

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** Keep the whole card inside the screen: only the body scrolls when the
     *  authorised order details are long, so short cards leave no empty gap. */
    private fun capBodyHeight(root: View, card: View, body: ScrollView) {
        val available = (root.height * 0.88f).toInt()
        if (available <= 0 || card.height <= available) return
        val fixedHeight = card.height - body.height
        val allowed = (available - fixedHeight).coerceAtLeast(dp(140))
        body.layoutParams = (body.layoutParams as LinearLayout.LayoutParams).apply { height = allowed }
        card.requestLayout()
    }
    private fun rounded(color: Int, radiusDp: Float): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radiusDp * resources.displayMetrics.density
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

    private fun showCancelReason(orderId: String, clientId: String = "") {
        val field = EditText(this).apply {
            hint = "اكتب سبب الإلغاء (إجباري)"
            minLines = 2
            maxLines = 5
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("إلغاء طلب العميل")
            .setMessage("لا يمكن إلغاء الطلب دون تسجيل السبب في سجل الموظف.")
            .setView(field)
            .setNegativeButton("رجوع", null)
            .setPositiveButton("تأكيد الإلغاء", null)
            .create()
        dialog.setOnShowListener {
            val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            confirm.setOnClickListener {
                val reason = field.text.toString().trim()
                if (reason.isEmpty()) {
                    field.error = "سبب الإلغاء مطلوب"
                    return@setOnClickListener
                }
                confirm.isEnabled = false
                thread(name = "kun-call-cancel-with-note") {
                    val result = KunCustomerServiceApi.updateState(this, orderId, "cancelled", cancelReason = reason, selectedClientId = clientId)
                    runOnUiThread {
                        Toast.makeText(this, result.message, Toast.LENGTH_LONG).show()
                        if (result.ok) { dialog.dismiss(); finish() }
                        else {
                            // Keep the typed reason in place. Show the actual server
                            // rejection inside the dialog rather than losing it in a toast.
                            dialog.setMessage("تعذر إلغاء الطلب: ${result.message}\nسبب الإلغاء لن يُفقد، صحّح المشكلة واضغط تأكيد مجددًا.")
                            confirm.isEnabled = true
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun showAddNote(orderId: String, clientId: String = "") {
        val field = EditText(this).apply {
            hint = "اكتب الملاحظة الداخلية"
            minLines = 2
            maxLines = 5
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("إضافة ملاحظة على الطلب")
            .setMessage("الملاحظة هتظهر في سجل الطلب في السيستم والتطبيق.")
            .setView(field)
            .setNegativeButton("رجوع", null)
            .setPositiveButton("حفظ الملاحظة", null)
            .create()
        dialog.setOnShowListener {
            val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            save.setOnClickListener {
                val note = field.text.toString().trim()
                if (note.isBlank()) {
                    field.error = "الملاحظة مطلوبة"
                    return@setOnClickListener
                }
                save.isEnabled = false
                thread(name = "kun-caller-add-note") {
                    val result = KunCustomerServiceApi.addNote(this, orderId, note, selectedClientId = clientId)
                    runOnUiThread {
                        if (result.ok) {
                            Toast.makeText(this, "تم حفظ الملاحظة في السيستم", Toast.LENGTH_SHORT).show()
                            dialog.dismiss()
                            finish()
                        } else {
                            dialog.setMessage("تعذر حفظ الملاحظة: ${result.message}")
                            save.isEnabled = true
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // This full-screen fallback must never draw customer data over Keyguard.
        setShowWhenLocked(false)
        window.statusBarColor = chrome
        window.navigationBarColor = ground

        val phone = intent.getStringExtra("phone").orEmpty()
        val incoming = intent.getBooleanExtra("incoming", false)
        val customer = CallerPayload.decode(intent.getStringExtra("kun_caller_payload"))
            ?: CustomerCache.lookup(this, phone) ?: run { finish(); return }
        val locked = (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
        openedWhileLocked = locked

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(24), dp(16), dp(24))
            setBackgroundColor(ground)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(surface, 20f)
            elevation = dp(8).toFloat()
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(14))
            background = rounded(chrome, 20f)
        }
        val headerText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        headerText.addView(TextView(this).apply {
            text = if (incoming) "مكالمة واردة" else "مكالمة صادرة"
            textSize = 12f
            setTextColor(Color.WHITE)
            alpha = .78f
        })
        headerText.addView(TextView(this).apply {
            text = if (locked) "عميل كن أونلاين" else customer.name.ifBlank { "عميل كن أونلاين" }
            textSize = 22f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, dp(3), 0, 0)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        header.addView(headerText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        // One total, in the header: the body never repeats the price.
        if (!locked) {
            val priceBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(5), dp(12), dp(5))
                background = rounded(0xFF1E4E7A.toInt(), 12f)
            }
            priceBox.addView(TextView(this).apply {
                text = "الإجمالي"
                textSize = 10f
                setTextColor(0xFFC9DFF3.toInt())
                gravity = Gravity.CENTER
            })
            priceBox.addView(TextView(this).apply {
                text = callerPriceText(customer.total)
                textSize = 19f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            })
            header.addView(priceBox)
        }
        card.addView(header)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }
        fun addLine(textValue: String, size: Float = 14f, color: Int = ink2, bold: Boolean = false) {
            if (textValue.isBlank()) return
            body.addView(TextView(this).apply {
                text = textValue
                textSize = size
                setTextColor(color)
                if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, dp(4), 0, dp(4))
            })
        }
        if (!locked) addLine(customer.phone, 15f, ink, true)
        if (!locked && customer.storeName.isNotBlank()) addLine("المتجر: ${customer.storeName}", 13f, chrome, true)
        if (!locked) addLine(listOfNotNull(
            callerDisplayRef(customer.orderRef).takeIf { it.isNotBlank() }?.let { "طلب $it" },
            stateText(customer.status).takeIf { it.isNotBlank() }
        ).joinToString(" • "), 13f, chrome, true)
        val paymentHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun displayPayment(status: String?) {
            paymentHost.removeAllViews()
            val label = when (status) {
                "paid" -> "✓ مدفوع بالكامل"
                "refunded" -> "↩ تم رد المبلغ"
                else -> return
            }
            paymentHost.addView(TextView(this).apply {
                text = label
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(if (status == "paid") 0xFF13774C.toInt() else 0xFF9F3341.toInt())
                background = rounded(if (status == "paid") 0xFFE6F8ED.toInt() else 0xFFFCECEF.toInt(), 10f)
                setPadding(dp(10), dp(7), dp(10), dp(7))
            })
        }
        if (!locked) {
            displayPayment(customer.paymentStatus)
            body.addView(paymentHost)
        }
        if (!locked) {
            customer.product?.takeIf { it.isNotBlank() }?.let { addLine(it, 14f, ink) }
            addLine(callerCompactAddress(customer.gov, customer.address), 13f)
            customer.note?.takeIf { it.isNotBlank() }?.let { addLine("ملاحظة: $it", 13f) }
            addLine(callerPreviousOrdersText(customer.previousOrders), 12f, if (customer.previousOrders > 0) chrome else ink2, true)
        }
        val detailsHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        if (!locked && !customer.orderId.isNullOrBlank()) {
            detailsHost.addView(TextView(this).apply {
                text = "جاري تحميل تفاصيل الطلب الكاملة…"
                textSize = 12f
                setTextColor(ink2)
            })
            body.addView(detailsHost)
        }
        val bodyScroll = ScrollView(this).apply {
            addView(body)
        }
        card.addView(bodyScroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(12))
        }
        fun action(label: String, bg: Int, fg: Int, click: (Button) -> Unit): Button =
            Button(this).apply {
                // Single-line labels with one shared height and type size.
                text = label.replace('\n', ' ')
                isAllCaps = false
                textSize = 11f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(fg)
                backgroundTintList = ColorStateList.valueOf(bg)
                minWidth = 0
                minimumWidth = 0
                minHeight = dp(52)
                setPadding(dp(3), 0, dp(3), 0)
                setOnClickListener { click(this) }
            }
        val decisionButtons = mutableListOf<Button>()
        fun setDecisionsEnabled(enabled: Boolean) {
            decisionButtons.forEach { it.isEnabled = enabled }
        }
        fun decision(orderId: String, target: String) {
            if (decisionButtons.any { !it.isEnabled }) return
            if (target == "cancelled") {
                showCancelReason(orderId, customer.clientId)
                return
            }
            setDecisionsEnabled(false)
            thread(name = "kun-fallback-call-decision") {
                val result = KunCustomerServiceApi.updateState(
                    this, orderId, target,
                    selectedClientId = customer.clientId,
                    selectedStoreId = customer.storeId
                )
                runOnUiThread {
                    Toast.makeText(this, if (result.ok) {
                        when (target) {
                            "confirmed" -> "تم تأكيد الطلب"
                            "cancelled" -> "تم إلغاء الطلب بواسطة العميل"
                            else -> "تم نقل الأوردر إلى العميل لا يرد"
                        }
                    } else result.message, Toast.LENGTH_LONG).show()
                    if (result.ok) finish() else setDecisionsEnabled(true)
                }
            }
        }
        val canQuickDecide = customer.status.orEmpty().lowercase() !in setOf("shipped", "signed", "collected", "cancelled", "returned")
        if (!locked && canQuickDecide) {
            customer.orderId?.takeIf { it.isNotBlank() }?.let { orderId ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                }
                val buttons = listOf(
                    action("العميل\nلا يرد", 0xFFB45309.toInt(), Color.WHITE) { decision(orderId, "no_answer") },
                    action("تم\nالتأكيد", pine, Color.WHITE) { decision(orderId, "confirmed") },
                    action("العميل\nلغى", 0xFFAE3446.toInt(), Color.WHITE) { decision(orderId, "cancelled") }
                )
                decisionButtons += buttons
                buttons.forEach { row.addView(it, LinearLayout.LayoutParams(0, dp(54), 1f).apply { setMargins(dp(2), 0, dp(2), 0) }) }
                actions.addView(row)
            }
        }
        val secondary = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        if (!locked) {
            customer.orderId?.takeIf { it.isNotBlank() }?.let { id ->
                // Shipping edit is a secondary action, like the rest of this row.
                secondary.addView(action("تعديل بيانات\nالشحن J&T", ground, chrome) {
                    startActivity(Intent(this@CallerCardActivity, CallerJntOrderEditActivity::class.java).apply {
                        putExtra(CallerJntOrderEditActivity.EXTRA_ORDER_ID, id)
                        putExtra(CallerJntOrderEditActivity.EXTRA_CLIENT_ID, customer.clientId)
                        putExtra(CallerJntOrderEditActivity.EXTRA_STORE_ID, customer.storeId)
                        putExtra(CallerJntOrderEditActivity.EXTRA_SHIPPING_ONLY, true)
                    })
                    finish()
                }, LinearLayout.LayoutParams(0, dp(44), 1.45f).apply { setMargins(dp(2), 0, dp(2), 0) })
                secondary.addView(action("الملاحظات", ground, ink) { showAddNote(id, customer.clientId) },
                    LinearLayout.LayoutParams(0, dp(44), 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
            }
        }
        secondary.addView(action("إغلاق", ground, ink2) { finish() },
            LinearLayout.LayoutParams(0, dp(44), 0.8f).apply { setMargins(dp(2), 0, dp(2), 0) })
        actions.addView(secondary)
        card.addView(actions)
        root.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        setContentView(root)
        root.post { capBodyHeight(root, card, bodyScroll) }
        if (!locked && !customer.orderId.isNullOrBlank()) {
            thread(name = "kun-call-card-details") {
                val result = KunCustomerServiceApi.fetchOrderDetails(this, customer.orderId,
                    selectedClientId = customer.clientId, selectedStoreId = customer.storeId)
                runOnUiThread {
                    val stillUnlocked = !(getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
                    if (!isFinishing && stillUnlocked) {
                        if (result.ok) {
                            val latestPayment = result.data.optJSONObject("order")?.optString("paymentStatus")
                            if (!latestPayment.isNullOrBlank()) displayPayment(latestPayment)
                            renderCallerFullDetails(this, detailsHost, result.data)
                            capBodyHeight(root, card, bodyScroll)
                        }
                        else detailsHost.addView(TextView(this).apply {
                            text = "تعذر تحميل التفاصيل: ${result.message}"
                            textSize = 12f
                            setTextColor(ink2)
                        })
                    }
                }
            }
        }
        if (!locked && intent.getBooleanExtra("start_cancel", false)) {
            customer.orderId?.takeIf { it.isNotBlank() }?.let { showCancelReason(it, customer.clientId) }
        } else if (!locked && intent.getBooleanExtra("start_note", false)) {
            customer.orderId?.takeIf { it.isNotBlank() }?.let { showAddNote(it, customer.clientId) }
        }
    }
}
