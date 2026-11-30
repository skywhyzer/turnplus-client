package com.turnplus.engine.wdtt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** T11: юнит-тесты политики MTU (парсинг RAWCONF + clamp WG MTU). */
class WdttMtuPolicyTest {

    @Test
    fun rawConfValidLineParsesIpDnsMtu() {
        val conf = WdttMtuPolicy.parseRawConfLine("RAWCONF:10.70.1.2|1.1.1.1,1.0.0.1|1300")
        assertEquals("10.70.1.2", conf?.ip)
        assertEquals("1.1.1.1,1.0.0.1", conf?.dnsCsv)
        assertEquals(1300, conf?.mtu)
    }

    @Test
    fun rawConfLineWithoutPrefixIsAlsoAccepted() {
        val conf = WdttMtuPolicy.parseRawConfLine("10.70.1.2|8.8.8.8|1240")
        assertEquals("10.70.1.2", conf?.ip)
        assertEquals(1240, conf?.mtu)
    }

    @Test
    fun rawConfTwoPartsRejected() {
        assertNull(WdttMtuPolicy.parseRawConfLine("10.70.1.2|1.1.1.1"))
    }

    @Test
    fun rawConfFourPartsRejected() {
        assertNull(WdttMtuPolicy.parseRawConfLine("10.70.1.2|1.1.1.1|1300|extra"))
    }

    @Test
    fun rawConfNonNumericMtuFallsBackTo1280() {
        val conf = WdttMtuPolicy.parseRawConfLine("10.70.1.2|1.1.1.1|abc")
        assertEquals(WdttMtuPolicy.DEFAULT_RAW_MTU_FALLBACK, conf?.mtu)
        assertEquals(1280, conf?.mtu)
    }

    @Test
    fun rawConfEmptyIpRejected() {
        assertNull(WdttMtuPolicy.parseRawConfLine("|1.1.1.1|1300"))
    }

    @Test
    fun rawConfWhitespaceAroundFieldsIsTrimmed() {
        val conf = WdttMtuPolicy.parseRawConfLine("  10.70.1.2 | 1.1.1.1 | 1300  ")
        assertEquals("10.70.1.2", conf?.ip)
        assertEquals("1.1.1.1", conf?.dnsCsv)
        assertEquals(1300, conf?.mtu)
    }

    @Test
    fun clampKeepsServerMtuInAllowedRange() {
        for (mtu in listOf(1200, 1220, 1240, 1280, 1300, 1500)) {
            assertEquals(mtu, WdttMtuPolicy.clampWgMtu(mtu))
        }
    }

    @Test
    fun clampRaisesTooSmallMtuToMinimum() {
        assertEquals(1200, WdttMtuPolicy.clampWgMtu(1000))
        assertEquals(1200, WdttMtuPolicy.clampWgMtu(1199))
        assertEquals(1200, WdttMtuPolicy.clampWgMtu(0))
    }

    @Test
    fun defaultConstantsAre1280() {
        assertEquals(1280, WdttMtuPolicy.DEFAULT_RAW_MTU_FALLBACK)
        assertEquals(1280, WdttMtuPolicy.DEFAULT_WG_MTU)
        assertEquals(1200, WdttMtuPolicy.MIN_WG_MTU)
    }
}
