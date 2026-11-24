package io.github.poo0123.speedhistory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StatsTest {
    @Test
    fun areaExtraction() {
        assertEquals("東京都見本区", Stats.area("東京都見本区例町１丁目２ 見本駅"))
        assertEquals("千葉県架空市中央区", Stats.area("千葉県架空市中央区試験町１０００"))
        assertEquals("千葉県仮名市", Stats.area("千葉県仮名市南例町仮名駅"))
        assertEquals("埼玉県試験市", Stats.area("埼玉県試験市北例町４丁目"))
        assertEquals("北海道見本市北区", Stats.area("北海道見本市北区本町１丁目"))
        assertEquals("神奈川県試験市西区", Stats.area("神奈川県試験市西区本町２丁目"))
        assertNull(Stats.area(""))
    }

    @Test
    fun medianAndGroups() {
        assertEquals(2.0, median(listOf(3.0, 1.0, 2.0)), 1e-9)
        assertEquals(2.5, median(listOf(4.0, 1.0, 2.0, 3.0)), 1e-9)
        val rows = listOf(
            SpeedResult(timestamp = 0, downloadMbps = 100.0, uploadMbps = 10.0, pingMs = 20.0, carrier = "docomo", connType = "5G"),
            SpeedResult(timestamp = 0, downloadMbps = 300.0, uploadMbps = 30.0, pingMs = 30.0, carrier = "docomo", connType = "5G"),
            SpeedResult(timestamp = 0, downloadMbps = 50.0, uploadMbps = 5.0, pingMs = 40.0, carrier = "au(KDDI)", connType = "4G(LTE)"),
        )
        val g = Stats.byCarrier(rows)
        assertEquals("docomo", g[0].label)
        assertEquals(2, g[0].count)
        assertEquals(200.0, g[0].medDown, 1e-9)
    }
}
