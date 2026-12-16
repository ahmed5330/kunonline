package com.kunonline.callerid

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileSummaryApiTest {
    private fun body(): String = JSONObject()
        .put("ok", true)
        .put("total", 42)
        .put("counts", JSONObject()
            .put("pending", 10).put("no_answer", 2).put("confirmed", 5)
            .put("preparing", 3).put("shipped", 4).put("signed", 12)
            .put("collected", 5).put("cancelled", 1))
        .put("revenue", JSONObject().put("all", 52000).put("collected", 17000))
        .put("avgOrderValue", 1238)
        .put("rates", JSONObject().put("confirmation", 69.0).put("delivery", 40.5))
        .put("recent", JSONArray().put(
            JSONObject().put("id", "o1").put("ref", "SO-1").put("name", "أحمد")
                .put("state", "pending").put("total", 650).put("date", "2026-12-16")
        ))
        .toString()

    @Test fun parsesCountsRevenueRatesAndRecentOrders() {
        val summary = KunMobileSummaryApi.readSummary(200, body())
        assertTrue(summary.ok)
        assertEquals(42, summary.total)
        assertEquals(12, summary.counts["signed"])
        assertEquals(17000.0, summary.revenueCollected, 0.001)
        assertEquals(1238.0, summary.averageOrderValue, 0.001)
        assertEquals(40.5, summary.deliveryRate, 0.001)
        assertEquals(listOf("o1"), summary.recent.map { it.id })
        assertEquals("SO-1", summary.recent.single().reference)
    }

    @Test fun metricsComeFromTheSummaryNotTheSnapshot() {
        val summary = KunMobileSummaryApi.readSummary(200, body())
        val metrics = v25SummaryMetrics(summary, profitFallback = -250.0)
        assertEquals(42, metrics.totalOrders)
        assertEquals(17000.0, metrics.revenue, 0.001)
        assertEquals(52000.0, metrics.revenueAll, 0.001)
        assertEquals("69.0%", metrics.confirmRate)
        assertEquals("40.5%", metrics.deliveryRate)
        assertEquals(29, metrics.confirmed)
        assertEquals(17, metrics.delivered)
        assertEquals(-250.0, metrics.profit, 0.001)
    }

    @Test fun missingEndpointFallsBackToTheSnapshot() {
        val result = KunMobileSummaryApi.readSummary(404, "")
        assertFalse(result.ok)
        assertTrue(result.unsupported)
    }

    @Test fun authFailureIsNotTreatedAsUnsupported() {
        val result = KunMobileSummaryApi.readSummary(401, "{\"error\":\"login\"}")
        assertFalse(result.ok)
        assertFalse(result.unsupported)
        assertTrue(result.message.isNotBlank())
    }
}
