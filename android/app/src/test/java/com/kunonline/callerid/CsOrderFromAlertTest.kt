package com.kunonline.callerid

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The customer-service screen shows a new order from the lightweight alert feed before the heavy
 * board refresh lands, so that mapping has to be right: a row without a tenant must be dropped
 * (never shown in the wrong store) and the visible facts must survive.
 */
class CsOrderFromAlertTest {
    private fun alert(extra: Map<String, Any> = emptyMap()): JSONObject {
        val json = JSONObject()
            .put("id", "O-1")
            .put("clientId", "CLI-1")
            .put("storeId", "STR-1")
            .put("storeName", "وفاق")
            .put("ref", "1042")
            .put("createdAt", "2026-12-16T19:12:14.120Z")
            .put("customerName", "رندا محمد")
            .put("customerPhone", "01050733957")
            .put("productName", "باندل وفاق")
            .put("productNote", "لون وردي")
            .put("quantity", 2)
            .put("total", 1250)
            .put("governorate", "أسيوط")
        extra.forEach { (key, value) -> json.put(key, value) }
        return json
    }

    @Test fun rowKeepsTheFactsTheCardShows() {
        val order = csOrderFromAlert(alert())!!
        assertEquals("O-1", order.id)
        assertEquals("وفاق", order.storeName)
        assertEquals("رندا محمد", order.name)
        assertEquals("01050733957", order.phone)
        assertEquals("باندل وفاق", order.product)
        assertEquals(2, order.qty)
        assertEquals(1250.0, order.total, 0.001)
        assertEquals("أسيوط", order.gov)
        assertEquals("2026-12-16", order.date)
        assertEquals("pending", order.state)
        assertEquals("1042", order.ref)
    }

    @Test fun rowWithoutTenantIsDroppedInsteadOfLeakingIntoTheWrongStore() {
        assertNull(csOrderFromAlert(alert(mapOf("storeId" to ""))))
        assertNull(csOrderFromAlert(alert(mapOf("clientId" to ""))))
        assertNull(csOrderFromAlert(alert(mapOf("id" to ""))))
    }

    @Test fun missingQuantityOrTotalNeverRendersAsZeroPieces() {
        val order = csOrderFromAlert(alert(mapOf("quantity" to 0, "total" to JSONObject.NULL)))!!
        assertEquals(1, order.qty)
        assertEquals(0.0, order.total, 0.001)
        assertTrue(order.contactLog.length() == 0)
    }
}
