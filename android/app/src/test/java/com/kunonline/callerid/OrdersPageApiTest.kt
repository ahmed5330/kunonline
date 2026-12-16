package com.kunonline.callerid

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class OrdersPageApiTest {
    @Test fun allTimePeriodSendsNoServerRange() {
        assertEquals("" to "", ordersPageRange(LocalDate.MIN, LocalDate.MAX))
    }

    @Test fun explicitPeriodSendsIsoRange() {
        assertEquals(
            "2026-12-01" to "2026-12-16",
            ordersPageRange(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 16))
        )
    }

    @Test fun chipTotalsUseServerStateCounts() {
        val counts = mapOf("pending" to 3, "new" to 2, "no_answer" to 1, "shipped" to 4)
        assertEquals(10, ordersPageTabCounts(counts, emptySet()))
        assertEquals(5, ordersPageTabCounts(counts, setOf("pending", "new")))
        assertEquals(0, ordersPageTabCounts(counts, setOf("returned")))
    }

    @Test fun missingEndpointFallsBackInsteadOfFailing() {
        val result = KunOrdersPageApi.readPage(404, "")
        assertFalse(result.ok)
        assertTrue(result.unsupported)
    }

    @Test fun authFailureIsNotTreatedAsUnsupported() {
        val result = KunOrdersPageApi.readPage(401, "{\"error\":\"need login\"}")
        assertFalse(result.ok)
        assertFalse(result.unsupported)
        assertTrue(result.message.isNotBlank())
    }

    @Test fun pageRowsParseIntoOrdersWithServerTotals() {
        val body = JSONObject()
            .put("rows", JSONArray().put(
                JSONObject().put("id", "o1").put("ref", "R-1").put("name", "Ahmed")
                    .put("phone", "01000000000").put("state", "pending").put("total", 150)
                    .put("date", "2026-12-15")
            ))
            .put("total", 771)
            .put("counts", JSONObject().put("pending", 12).put("shipped", 30))
        val result = KunOrdersPageApi.readPage(200, body.toString())
        assertTrue(result.ok)
        assertEquals(771, result.total)
        assertEquals(12, result.counts["pending"])
        assertEquals(listOf("o1"), result.orders.map { it.id })
        assertEquals("R-1", result.orders.single().ref)
        assertEquals(150.0, result.orders.single().total, 0.001)
        assertEquals("pending", result.orders.single().state)
    }
}
