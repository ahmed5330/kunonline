package com.kunonline.callerid

import org.junit.Assert.assertEquals
import org.junit.Test

class CallerCardFormatTest {
    @Test fun providerPrefixesAreStrippedFromTheOrderReference() {
        assertEquals("SO-1234", callerDisplayRef("easyorders:SO-1234"))
        assertEquals("SO-1234", callerDisplayRef("sheet:easyorders:SO-1234"))
        assertEquals("1042", callerDisplayRef(" 1042 "))
    }

    @Test fun longInternalIdsKeepOnlyTheReadableTail() {
        val uuid = "6f1c2a9e-8b74-4c31-9a11-7d2b0e5c8a43"
        assertEquals("#5c8a43", callerDisplayRef(uuid))
    }

    @Test fun blankReferenceHidesTheRow() {
        assertEquals("", callerDisplayRef(null))
        assertEquals("", callerDisplayRef(""))
        assertEquals("", callerDisplayRef("easyorders:"))
    }

    @Test fun priceIsShownInPoundsWithLatinDigits() {
        assertEquals("1,250 ج.م", callerPriceText(1250.0))
        assertEquals("99.5 ج.م", callerPriceText(99.5))
        assertEquals("—", callerPriceText(null))
        assertEquals("—", callerPriceText(0.0))
    }

    @Test fun previousOrderCountReadsAsASentence() {
        assertEquals("أول طلب للعميل", callerPreviousOrdersText(0))
        assertEquals("طلب سابق واحد", callerPreviousOrdersText(1))
        assertEquals("طلبان سابقان", callerPreviousOrdersText(2))
        assertEquals("4 طلبات سابقة", callerPreviousOrdersText(4))
        assertEquals("12 طلب سابق", callerPreviousOrdersText(12))
    }

    @Test fun addressCollapsesRepeatedImportedSegments() {
        assertEquals(
            "أسيوط - شارع الازهر - اعلي معمل الاهرام",
            callerCompactAddress("أسيوط", "أسيوط - شارع الازهر - اعلي معمل الاهرام، أسيوط، أسيوط")
        )
        assertEquals("الجيزة - الدقي", callerCompactAddress("الجيزة", "الدقي"))
        assertEquals("", callerCompactAddress(null, null))
    }
}
