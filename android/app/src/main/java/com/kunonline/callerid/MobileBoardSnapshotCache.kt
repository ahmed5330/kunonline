package com.kunonline.callerid

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Encrypted, session + tenant + selected-store + board-filter scoped snapshot.
 * This is READ-ONLY offline data, never an authorization source for mutations.
 * Each live refresh still passes the server's store ACL and session checks.
 */
object MobileBoardSnapshotCache {
    private const val DATABASE = "kun_mobile_customer_service_cache.db"
    private const val TABLE = "board_snapshots"
    private const val MAX_AGE_MS = 24L * 60 * 60 * 1000
    private const val MAX_ROWS = 800
    /** How long a row the server has not re-sent is still trusted to be in its cached status. */
    private const val STALE_ROW_MS = 30L * 60 * 1000

    internal fun scopeKey(session: String, clientId: String, storeId: String, state: String): String {
        val input = listOf("v1", session, clientId, storeId, state).joinToString("\u0000")
        return MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private class Storage(context: Context) :
        SQLiteOpenHelper(context.applicationContext, DATABASE, null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE $TABLE (scope_key TEXT PRIMARY KEY NOT NULL, encrypted_json TEXT NOT NULL, saved_at_ms INTEGER NOT NULL)")
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS $TABLE")
            onCreate(db)
        }
    }

    fun load(context: Context, session: String, clientId: String, storeId: String, state: String): JSONObject? =
        loadWithMeta(context, session, clientId, storeId, state)?.first

    /** The saved board plus when it was written and how big it is on disk. */
    fun loadWithMeta(
        context: Context,
        session: String,
        clientId: String,
        storeId: String,
        state: String
    ): Triple<JSONObject, Long, Int>? {
        if (session.isBlank() || clientId.isBlank()) return null
        return runCatching {
            val item = Storage(context).use { db ->
                db.readableDatabase.query(TABLE, arrayOf("encrypted_json", "saved_at_ms"),
                    "scope_key=?", arrayOf(scopeKey(session, clientId, storeId, state)),
                    null, null, null, "1").use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) to cursor.getLong(1) else null
                }
            } ?: return@runCatching null
            val age = System.currentTimeMillis() - item.second
            if (age < 0 || age > MAX_AGE_MS) return@runCatching null
            val decoded = SecureStore.decrypt(item.first) ?: return@runCatching null
            val parsed = JSONObject(decoded).takeIf { it.optJSONArray("orders") != null }
                ?: return@runCatching null
            Triple(parsed, item.second, decoded.toByteArray(Charsets.UTF_8).size)
        }.getOrNull()
    }

    fun save(context: Context, session: String, clientId: String, storeId: String, state: String, data: JSONObject): Boolean {
        if (session.isBlank() || clientId.isBlank() || data.optJSONArray("orders") == null) return false
        return runCatching {
            val key = scopeKey(session, clientId, storeId, state)
            Storage(context).use { helper ->
                val db = helper.writableDatabase
                db.beginTransaction()
                try {
                    val merged = mergeRows(db, key, data)
                    val encrypted = SecureStore.encrypt(merged.toString())
                    val values = ContentValues().apply {
                        put("scope_key", key)
                        put("encrypted_json", encrypted)
                        put("saved_at_ms", System.currentTimeMillis())
                    }
                    check(db.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
                    // Revoke access to snapshots from previously selected stores.
                    db.delete(TABLE, "scope_key<>?", arrayOf(key))
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            true
        }.getOrDefault(false)
    }

    /**
     * Keep the rows we already have and let this page replace the ones it carries.
     *
     * A refresh only reads the first page, so replacing the whole snapshot would throw away the
     * rows the agent had already paged to. Keeping them means the queue the agent left open is
     * still there on the next cold start; a row that comes back from the server wins by id.
     */
    private fun mergeRows(db: SQLiteDatabase, key: String, incoming: JSONObject): JSONObject {
        val previous = db.query(TABLE, arrayOf("encrypted_json"), "scope_key=?", arrayOf(key),
            null, null, null, "1").use { cursor ->
            if (!cursor.moveToFirst()) null else SecureStore.decrypt(cursor.getString(0))
        }?.let { runCatching { JSONObject(it) }.getOrNull() }

        val rows = LinkedHashMap<String, JSONObject>()
        val now = System.currentTimeMillis()
        fun absorb(array: org.json.JSONArray?, fresh: Boolean) {
            if (array == null) return
            for (i in 0 until array.length()) {
                val row = array.optJSONObject(i) ?: continue
                val id = row.optString("id")
                if (id.isBlank()) continue
                if (fresh) {
                    row.put("seenAt", now)
                    rows[id] = row
                } else {
                    // A row the server has not confirmed recently may have moved to another status
                    // (confirmed, cancelled) and must not sit in the queue looking pending forever.
                    val seen = row.optLong("seenAt", 0L)
                    if (now - seen <= STALE_ROW_MS) rows[id] = row
                }
            }
        }
        absorb(previous?.optJSONArray("orders"), fresh = false)
        absorb(incoming.optJSONArray("orders"), fresh = true)

        val merged = JSONObject(incoming.toString())
        val array = org.json.JSONArray()
        var kept = 0
        for (row in rows.values) {
            if (kept >= MAX_ROWS) break
            array.put(row)
            kept++
        }
        merged.put("orders", array)
        merged.put("cachedRows", kept)
        return merged
    }

    fun clear(context: Context) {
        runCatching { Storage(context).use { it.writableDatabase.delete(TABLE, null, null) } }
    }
}
