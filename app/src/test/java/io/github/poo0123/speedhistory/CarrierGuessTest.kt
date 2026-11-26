package io.github.poo0123.speedhistory

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarrierGuessTest {
    @Test
    fun majorCarriersOnMobile() {
        fun c(ip: String, conn: String = "5G") = CarrierGuess.carrierFor(conn, CarrierGuess.orgFor(ip))
        assertEquals("docomo", c("49.97.1.2"))
        assertEquals("docomo", c("240a:61:1:2::1"))
        assertEquals("au(KDDI)", c("2001:268:1:2::1"))
        assertEquals("au(KDDI)", c("106.133.5.6", "4G(LTE)"))
        assertEquals("楽天モバイル", c("133.106.200.10"))
        assertEquals("楽天モバイル", c("240b:c010:1::1"))
        assertEquals("SoftBank", c("126.1.2.20"))
        assertEquals("SoftBank", c("60.100.1.1", "4G(LTE)"))
        assertEquals("SoftBank", c("2400:2200:1::1"))
    }

    @Test
    fun mvnoAndFixedLinesAndUnknown() {
        fun c(ip: String, conn: String) = CarrierGuess.carrierFor(conn, CarrierGuess.orgFor(ip))
        assertEquals("IIJ", c("2001:240:1:2::1", "4G(LTE)"))
        assertEquals("OCN", c("153.240.1.1", "5G"))
        assertEquals("Wi-Fi", c("2400:4051:1:2::1", "Wi-Fi"))      // 固定回線は Wi-Fi
        assertEquals("Wi-Fi", c("126.1.2.20", "Wi-Fi"))         // SoftBank 光なども Wi-Fi
        assertEquals("Wi-Fi", c("153.240.1.1", "不明"))            // 種別不明＋固定回線事業者
        assertEquals("SoftBank", c("126.1.2.20", "不明"))       // 種別不明＋大手
        assertEquals("不明", c("8.8.8.8", "5G"))                   // 表にない（海外ローミング等）
        assertEquals("不明", c("not-an-ip", "5G"))
        assertNull(CarrierGuess.orgFor("example.com"))             // ホスト名は名前解決しない
    }

    @Test
    fun orgNamesFromRegistry() {
        assertEquals("SoftBank", CarrierGuess.majorFromOrg("Japan Nation-wide Network of Softbank Corp."))
        assertEquals("docomo", CarrierGuess.majorFromOrg("NTT DoCoMo, Inc."))
        assertNull(CarrierGuess.majorFromOrg("NTT DOCOMO BUSINESS,Inc."))
        assertEquals("au(KDDI)", CarrierGuess.majorFromOrg("KDDI CORPORATION"))
        assertEquals("楽天モバイル", CarrierGuess.majorFromOrg("Rakuten Mobile Network, Inc."))
        assertNull(CarrierGuess.majorFromOrg("Optage Inc."))
        assertEquals("オプテージ(mineo等)", CarrierGuess.shortOrg("Optage Inc."))
        assertEquals("OCN", CarrierGuess.shortOrg("Open Computer Network"))
        assertEquals("OCN", CarrierGuess.shortOrg("NTT DOCOMO BUSINESS,Inc."))
        assertEquals("ASAHIネット", CarrierGuess.shortOrg("ASAHI Net, Inc."))
        assertEquals("Singapore Telecommunications", CarrierGuess.shortOrg("Singapore Telecommunications Ltd"))
        org.junit.Assert.assertTrue(CarrierGuess.isRegistry("Asia Pacific Network Information Centre"))
        org.junit.Assert.assertFalse(CarrierGuess.isRegistry("Singapore Telecommunications Ltd"))
    }

    @Test
    fun networkPrefix() {
        assertEquals("126.1.2.0/24", CarrierGuess.prefixOf("126.1.2.20"))
        assertEquals("2001:268:1::/48", CarrierGuess.prefixOf("2001:268:1:2:3:4:5:6"))
        assertEquals("240a:61:0::/48", CarrierGuess.prefixOf("240a:61::1"))
        assertEquals("", CarrierGuess.prefixOf(""))
    }

    @Test
    fun addressPoolSeparatesSims() {
        // au と povo は KDDI の中で別のアドレス帯（IPv6 は /36 単位）
        assertEquals("2001:268:9000::/36", CarrierGuess.poolOf("2001:268:9a01::/48"))
        assertEquals("2001:268:9000::/36", CarrierGuess.poolOf(CarrierGuess.prefixOf("2001:268:9abc:1:2:3:4:5")))
        assertEquals("2001:268:e000::/36", CarrierGuess.poolOf("2001:268:e001::/48"))
        assertEquals("2001:268:b000::/36", CarrierGuess.poolOf(CarrierGuess.prefixOf("2001:268:b123:1:2:3:4:5")))
        assertEquals("240a:61:0::/36", CarrierGuess.poolOf("240a:61:c01::/48"))
        assertEquals("106.128.0.0/16", CarrierGuess.poolOf("106.128.1.0/24"))
        assertEquals("", CarrierGuess.poolOf(""))
    }

    @Test
    fun simOperatorNames() {
        assertEquals("povo", CarrierGuess.simLabel("povo"))
        assertEquals("au(KDDI)", CarrierGuess.simLabel("au"))
        assertEquals("au(KDDI)", CarrierGuess.simLabel("KDDI"))
        assertEquals("docomo", CarrierGuess.simLabel("NTT DOCOMO"))
        assertEquals("UQ mobile", CarrierGuess.simLabel("UQ mobile"))
        assertEquals("楽天モバイル", CarrierGuess.simLabel("Rakuten"))
        assertEquals("Y!mobile", CarrierGuess.simLabel("Y!mobile"))
        assertEquals("IIJmio", CarrierGuess.simLabel(" IIJmio "))
        assertNull(CarrierGuess.simLabel(""))
    }

    @Test
    fun rdapOrganization() {
        val remarks = JSONObject("""{"name":"BBTEC","remarks":[{"description":["Japan Nation-wide Network of Softbank Corp."]}]}""")
        assertEquals("Japan Nation-wide Network of Softbank Corp.", NetLookup.organization(remarks))
        val vcard = JSONObject("""{"name":"X","entities":[{"vcardArray":["vcard",[["version",{},"text","4.0"],["fn",{},"text","Optage Inc."]]]}]}""")
        assertEquals("Optage Inc.", NetLookup.organization(vcard))
        assertEquals("ONLYNAME", NetLookup.organization(JSONObject("""{"name":"ONLYNAME"}""")))
        assertNull(NetLookup.organization(JSONObject("{}")))
    }
}
