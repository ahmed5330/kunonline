package com.kunonline.callerid

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidAuditFixesTest {
    private fun sampleOrder(
        id: String,
        state: String,
        total: Double,
        productCost: Double,
        shippingCost: Double,
        otherCost: Double = 0.0
    ) = OrderUi(
        id = id,
        ref = id,
        name = "عميل",
        phone = "01000000000",
        state = state,
        checkpoint = "",
        total = total,
        gov = "القاهرة",
        address = "",
        product = "منتج",
        qty = 1,
        awb = "",
        date = "2026-12-25",
        note = "",
        source = "manual",
        productCost = productCost,
        shippingCost = shippingCost,
        otherCost = otherCost
    )

    @Test fun homeMetricsExcludeUnconfirmedAndCancelledFromProfit() {
        val orders = listOf(
            sampleOrder(id = "1", state = "confirmed", total = 500.0, productCost = 200.0, shippingCost = 50.0),
            sampleOrder(id = "2", state = "pending", total = 1000.0, productCost = 100.0, shippingCost = 0.0),
            sampleOrder(id = "3", state = "cancelled", total = 800.0, productCost = 100.0, shippingCost = 0.0),
            sampleOrder(id = "4", state = "returned", total = 600.0, productCost = 100.0, shippingCost = 50.0)
        )
        val metrics = v25HomeMetrics(orders)
        assertEquals(250.0, metrics.profit, 0.001)
        assertEquals(1, metrics.confirmed)
        assertEquals(4, metrics.totalOrders)
    }

    @Test fun csOrderFromAlertUsesCairoTimezoneDate() {
        val row = JSONObject()
            .put("id", "O-CAIRO")
            .put("clientId", "CLI-1")
            .put("storeId", "STR-1")
            .put("storeName", "متجر القاهرة")
            .put("ref", "2001")
            .put("createdAt", "2026-12-16T22:30:00.000Z")
            .put("customerName", "أحمد")
            .put("customerPhone", "01000000000")
            .put("productName", "منتج")
            .put("quantity", 1)
            .put("total", 300.0)
        val order = csOrderFromAlert(row)
        assertNotNull(order)
        // 22:30 UTC in December is 00:30 next day in Africa/Cairo (UTC+2).
        assertEquals("2026-12-17", order!!.date)
    }

    @Test fun callerPayloadRequiresTenantAndStoreScope() {
        val scoped = CallerPayload.encode(
            CallerCustomer(
                name = "عميل اختبار",
                phone = "01012345678",
                orderId = "ORD-99",
                orderRef = "99",
                status = "pending",
                product = "منتج",
                total = 450.0,
                gov = "القاهرة",
                address = null,
                note = null,
                previousOrders = 0,
                clientId = "CLI-ADMIN",
                storeId = "STR-1"
            )
        )
        val decoded = CallerPayload.decode(scoped)
        assertNotNull(decoded)
        assertEquals("CLI-ADMIN", decoded!!.clientId)
        assertEquals("STR-1", decoded.storeId)

        assertNull(CallerPayload.decode(JSONObject(scoped).put("storeId", "").toString()))
        assertNull(CallerPayload.decode(JSONObject(scoped).put("clientId", "").toString()))
    }

    @Test fun mobileSyncSessionOmitsMalformedLeadingAmpersandWhenQueryEmpty() {
        val seenPaths = mutableListOf<String>()
        val session = MobileSyncSession(
            elapsedTime = { 1000L },
            network = { _, path ->
                seenPaths += path
                val body = JSONObject()
                    .put("protocol", 1)
                    .put("mode", "reset")
                    .put("cursor", "cur_1")
                    .put("state", JSONObject().put("orders", org.json.JSONArray()))
                MobileSyncResponse(200, body)
            }
        )
        session.fetch("ko_session=abc", "/api/state")
        session.fetch("ko_session=abc", "/api/state")
        assertEquals("/api/mobile/state-sync", seenPaths[0])
        assertEquals("/api/mobile/state-sync?cursor=cur_1", seenPaths[1])
        assertFalse(seenPaths.any { it.contains("?&") })
        assertTrue(seenPaths.size == 2)
    }
}
