package com.kunonline.callerid

import android.content.Context

/**
 * Honest, on-device numbers for the customer-service screen.
 *
 * The whole point of the local board cache is that the queue shows up before the network answers,
 * so the app has to be able to say how fast that actually was and how old the saved copy is.
 * Nothing here is sent anywhere; it is only shown in Settings so a real device can be measured.
 */
object CsBoardMetrics {
    private const val PREFS = "kun_cs_board_metrics"
    private const val KEY_OPEN_MS = "open_ms"
    private const val KEY_OPEN_AT = "open_at"
    private const val KEY_OPEN_AGE_MS = "open_age_ms"
    private const val KEY_OPEN_ROWS = "open_rows"
    private const val KEY_OPEN_BYTES = "open_bytes"
    private const val KEY_NET_MS = "net_ms"
    private const val KEY_NET_AT = "net_at"
    private const val KEY_NET_ROWS = "net_rows"
    private const val KEY_BG_AT = "bg_at"
    private const val KEY_BG_MS = "bg_ms"
    private const val KEY_BG_OK = "bg_ok"
    private const val KEY_BG_COUNT = "bg_count"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** How long the saved board took to become visible, and what was in it. */
    internal fun recordOpen(context: Context, readMs: Long, ageMs: Long, rows: Int, bytes: Int) {
        prefs(context).edit()
            .putLong(KEY_OPEN_MS, readMs)
            .putLong(KEY_OPEN_AT, System.currentTimeMillis())
            .putLong(KEY_OPEN_AGE_MS, ageMs)
            .putInt(KEY_OPEN_ROWS, rows)
            .putInt(KEY_OPEN_BYTES, bytes)
            .apply()
    }

    internal fun recordNetwork(context: Context, ms: Long, rows: Int) {
        prefs(context).edit()
            .putLong(KEY_NET_MS, ms)
            .putLong(KEY_NET_AT, System.currentTimeMillis())
            .putInt(KEY_NET_ROWS, rows)
            .apply()
    }

    /** A refresh that ran with the app closed. This is what proves the background path works. */
    internal fun recordBackground(context: Context, ok: Boolean, ms: Long) {
        val store = prefs(context)
        store.edit()
            .putLong(KEY_BG_AT, System.currentTimeMillis())
            .putLong(KEY_BG_MS, ms)
            .putBoolean(KEY_BG_OK, ok)
            .putInt(KEY_BG_COUNT, store.getInt(KEY_BG_COUNT, 0) + 1)
            .apply()
    }

    internal data class Snapshot(
        val openMs: Long,
        val openAt: Long,
        val openAgeMs: Long,
        val openRows: Int,
        val openBytes: Int,
        val netMs: Long,
        val netAt: Long,
        val netRows: Int,
        val backgroundAt: Long,
        val backgroundMs: Long,
        val backgroundOk: Boolean,
        val backgroundCount: Int
    )

    internal fun snapshot(context: Context): Snapshot {
        val s = prefs(context)
        return Snapshot(
            openMs = s.getLong(KEY_OPEN_MS, -1),
            openAt = s.getLong(KEY_OPEN_AT, 0),
            openAgeMs = s.getLong(KEY_OPEN_AGE_MS, -1),
            openRows = s.getInt(KEY_OPEN_ROWS, 0),
            openBytes = s.getInt(KEY_OPEN_BYTES, 0),
            netMs = s.getLong(KEY_NET_MS, -1),
            netAt = s.getLong(KEY_NET_AT, 0),
            netRows = s.getInt(KEY_NET_ROWS, 0),
            backgroundAt = s.getLong(KEY_BG_AT, 0),
            backgroundMs = s.getLong(KEY_BG_MS, -1),
            backgroundOk = s.getBoolean(KEY_BG_OK, false),
            backgroundCount = s.getInt(KEY_BG_COUNT, 0)
        )
    }

    internal fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }
}
