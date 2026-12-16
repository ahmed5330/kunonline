package com.kunonline.callerid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The new-order alert only sounds when the background monitor polls often enough and each
 * store keeps its own notification channel (Android stores the chosen sound per channel).
 */
class OrderAlertsTest {
    @Test fun backgroundMonitorPollsWellInsideTheOldFifteenMinuteWindow() {
        assertTrue(
            "background poll must stay under 30s to feel instant",
            OrderAlertService.POLL_INTERVAL_MS in 10_000L..30_000L
        )
    }

    @Test fun eachStoreKeepsItsOwnNotificationChannelSoEachSoundSurvives() {
        val first = OrderNotifications.channelId("CLI-1", "STORE-1")
        val second = OrderNotifications.channelId("CLI-1", "STORE-2")
        assertNotEquals(first, second)
        assertEquals(first, OrderNotifications.channelId("CLI-1", "STORE-1"))
        assertTrue(first.startsWith("kun_orders_"))
    }

    @Test fun alertBodyCarriesTheFactsStaffNeedOnTheLockScreen() {
        val text = OrderNotifications.displayText(
            NewOrderAlert(
                orderId = "O-1",
                customerName = "رندا محمد",
                customerPhone = "01050733957",
                productName = "باندل وفاق",
                quantity = 2,
                total = 1250.0,
                governorate = "أسيوط"
            )
        )
        assertTrue(text.contains("رندا محمد"))
        assertTrue(text.contains("01050733957"))
        assertTrue(text.contains("باندل وفاق × 2"))
        assertTrue(text.contains("أسيوط"))
    }

    @Test fun testAlertIsLabelledAsATestNotAsARealOrder() {
        assertEquals("اختبار صوت إشعار المتجر", OrderNotifications.displayText(NewOrderAlert(orderId = "test", isTest = true)))
    }
}
