package com.kunonline.callerid

import android.os.SystemClock
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class MobileSyncResponse(val code: Int, val body: JSONObject, val changed: Boolean = true)

/** Session-scoped baselines shared by UI, background sync and caller ID. */
/**
 * Keep the state and customer-service transport pools independent.
 * Previously one global monitor was held during all network reads (up to
 * 30 seconds each), serializing two unrelated loading requests.
 */
object MobileSyncClient {
    private val state = MobileSyncSession()
    private val board = MobileSyncSession()

    fun clear() {
        state.clear()
        board.clear()
    }

    fun fetch(cookie: String, source: String, forceFull: Boolean = false): MobileSyncResponse =
        (if (source.substringBefore('?') == "/api/state") state else board)
            .fetch(cookie, source, forceFull)
}

internal class MobileSyncSession(
    private val elapsedTime: () -> Long = { SystemClock.elapsedRealtime() },
    private val network: ((String, String) -> MobileSyncResponse)? = null
) {
    private var activeCookie = ""
    private val states = linkedMapOf<String, MobileSyncAccumulator>()
    private var legacyUntil = 0L

    @Synchronized fun clear() {
        activeCookie = ""
        states.clear()
        legacyUntil = 0L
    }

    @Synchronized fun fetch(cookie: String, source: String, forceFull: Boolean = false): MobileSyncResponse {
        if (cookie != activeCookie) {
            clear()
            activeCookie = cookie
        }
        if (forceFull) states.remove(source)
        if (states.size >= 8 && !states.containsKey(source)) states.remove(states.keys.first())
        val accumulator = states.getOrPut(source) { MobileSyncAccumulator() }
        val endpoint = if (source.substringBefore('?') == "/api/state") "/api/mobile/state-sync" else "/api/mobile/board-sync"
        val query = source.substringAfter('?', "")
        val queryParts = buildList {
            if (query.isNotBlank()) add(query)
            if (accumulator.cursor.isNotBlank()) add("cursor=" + URLEncoder.encode(accumulator.cursor, "UTF-8"))
        }.joinToString("&")
        val syncPath = if (queryParts.isBlank()) endpoint else "$endpoint?$queryParts"
        val useLegacy = elapsedTime() < legacyUntil
        val response = if (useLegacy) get(cookie, source) else get(cookie, syncPath)
        if (response.code == 401 || response.code == 403) {
            clear()
            return response
        }
        if (response.code == 404 || response.code == 405) {
            legacyUntil = elapsedTime() + 300_000L
            states.remove(source)
            return loadAuthoritative(cookie, source)
        }
        if (response.code in 500..599) {
            // The delta layer is an optimisation only. If it has a transient server
            // problem, immediately fall back to the authoritative source so orders
            // never stop refreshing just because delta transport is unavailable.
            val authoritative = loadAuthoritative(cookie, source)
            if (authoritative.code == 401 || authoritative.code == 403) return authoritative
            if (authoritative.code in 200..299) {
                legacyUntil = elapsedTime() + 60_000L
                states.remove(source)
                return authoritative
            }
            return response
        }
        if (response.code !in 200..299) return response
        if (useLegacy) return response
        val changed = try {
            accumulator.accept(response.body)
        } catch (_: Exception) {
            // Never merge a partial/corrupt delta. Rebase once from the server.
            states.remove(source)
            val resetPath = if (query.isBlank()) endpoint else "$endpoint?$query"
            val reset = get(cookie, resetPath)
            if (reset.code == 401 || reset.code == 403) {
                clear()
                return reset
            }
            if (reset.code !in 200..299) {
                val authoritative = loadAuthoritative(cookie, source)
                if (authoritative.code in 200..299) legacyUntil = elapsedTime() + 60_000L
                return authoritative
            }
            val fresh = MobileSyncAccumulator()
            try {
                fresh.accept(reset.body)
            } catch (_: Exception) {
                val authoritative = loadAuthoritative(cookie, source)
                if (authoritative.code in 200..299) legacyUntil = elapsedTime() + 60_000L
                return authoritative
            }
            states[source] = fresh
            return MobileSyncResponse(200, JSONObject(requireNotNull(fresh.state).toString()))
        }
        // An unchanged cursor reuses its immutable-by-convention baseline.
        // Cloning thousands of orders on every heartbeat was expensive.
        val baseline = requireNotNull(accumulator.state)
        return MobileSyncResponse(200, if (changed) JSONObject(baseline.toString()) else baseline, changed)
    }

    private fun loadAuthoritative(cookie: String, source: String): MobileSyncResponse {
        val response = get(cookie, source)
        if (response.code == 401 || response.code == 403) clear()
        return response
    }

    private fun get(cookie: String, path: String): MobileSyncResponse {
        network?.let { return it(cookie, path) }
        val connection = (URL("https://app.kun-online.com" + path).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = 10_000
            readTimeout = 20_000
            setRequestProperty("Cookie", cookie)
            setRequestProperty("Accept", "application/json")
            setRequestProperty("X-Kun-Mobile", "native-android/${BuildConfig.VERSION_NAME}")
        }
        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            val body = runCatching { JSONObject(text) }.getOrDefault(JSONObject())
            return MobileSyncResponse(code, body)
        } finally {
            connection.disconnect()
        }
    }
}
