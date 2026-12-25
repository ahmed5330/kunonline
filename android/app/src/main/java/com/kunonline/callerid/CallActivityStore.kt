package com.kunonline.callerid

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class ActiveCallActivity(
    val orderId: String,
    val phone: String,
    val incoming: Boolean,
    val startedAt: Long
)

object CallActivityStore {
    private const val PREFS = "kun_active_calls_v25"
    private const val ENCRYPTED_BLOB_KEY = "_enc_calls_v2"
    private const val TTL_MS = 5L * 60L * 1000L

    @Synchronized
    fun mark(context: Context, orderId: String?, phone: String, incoming: Boolean, now: Long = System.currentTimeMillis()) {
        val id = orderId.orEmpty().trim()
        if (id.isBlank()) return
        val cleanPhone = PhoneNormalizer.normalize(phone)
        val current = active(context, now).filterNot { it.orderId == id }.toMutableList()
        current.add(0, ActiveCallActivity(orderId = id, phone = cleanPhone, incoming = incoming, startedAt = now))
        persist(context, current.take(40))
    }

    /**
     * Only a call actually seen by Android's screening service is counted.
     * Cached and live caller lookups may report the same event twice.
     */
    @Synchronized fun markObserved(context: Context, orderId: String?, phone: String, incoming: Boolean,
                                    now: Long = System.currentTimeMillis()): Boolean {
        val id = orderId.orEmpty().trim()
        if (id.isBlank()) return false
        val normalized = PhoneNormalizer.normalize(phone)
        val duplicate = active(context, now).any {
            it.phone == normalized && it.incoming == incoming &&
                now - it.startedAt in 0..15_000L
        }
        if (!duplicate) mark(context, id, normalized, incoming, now)
        return !duplicate
    }

    @Synchronized
    fun active(context: Context, now: Long = System.currentTimeMillis()): List<ActiveCallActivity> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // Scrub any legacy plaintext call entries written before v2.9.36 encryption.
        val legacyKeys = prefs.all.keys.filter { it != ENCRYPTED_BLOB_KEY }
        if (legacyKeys.isNotEmpty()) {
            prefs.edit().also { ed -> legacyKeys.forEach(ed::remove) }.apply()
        }
        val raw = SecureStore.get(context, PREFS, ENCRYPTED_BLOB_KEY) ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val live = mutableListOf<ActiveCallActivity>()
        var pruned = false
        for (i in 0 until array.length()) {
            val row = array.optJSONObject(i) ?: continue
            val orderId = row.optString("orderId").trim()
            val startedAt = row.optLong("startedAt", 0L)
            if (orderId.isBlank() || now - startedAt !in 0..TTL_MS) {
                pruned = true
                continue
            }
            live += ActiveCallActivity(
                orderId = orderId,
                incoming = row.optBoolean("incoming", false),
                phone = row.optString("phone"),
                startedAt = startedAt
            )
        }
        val sorted = live.sortedByDescending { it.startedAt }
        if (pruned) persist(context, sorted)
        return sorted
    }

    private fun persist(context: Context, rows: List<ActiveCallActivity>) {
        if (rows.isEmpty()) {
            SecureStore.put(context, PREFS, ENCRYPTED_BLOB_KEY, null)
            return
        }
        val array = JSONArray()
        rows.forEach { item ->
            array.put(
                JSONObject()
                    .put("orderId", item.orderId)
                    .put("phone", item.phone)
                    .put("incoming", item.incoming)
                    .put("startedAt", item.startedAt)
            )
        }
        SecureStore.put(context, PREFS, ENCRYPTED_BLOB_KEY, array.toString())
    }

    @Synchronized
    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
