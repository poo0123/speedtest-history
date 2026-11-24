package io.github.poo0123.speedhistory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CsvIOTest {
    private val ooklaJa = """
        日付,接続タイプ,緯度,経度,ダウンロード速度,ダウンロードのバイト数,アップロード速度,アップロードのバイト数,レイテンシ,サーバー,内部 IP,外部 IP,URL
        2026/11/24 5:11,5G,35.5,139.5,123.456,100000000,11.111,10000000,12,Tokyo,2001:268:1:2::1,2001:268:1:2::1,https://example/1
        2025/07/06 18:34,LTE,34.5,135.5,50.5,1,10.1,1,30,Tokyo,10.0.0.1,240a:61:1:2::1,https://example/2
        2024/10/08 1:28,LTE,35.1,136.9,40,1,5,1,40,Bunkyo,10.0.0.1,133.106.200.10,https://example/3
        2024/08/23 16:22,LTE,43.0,141.3,30,1,4,1,50,Tokyo,10.0.0.1,49.97.1.2,https://example/4
        2025/02/01 18:01,Wifi,33.6,130.4,500,1,300,1,8,Tokyo,192.168.0.2,2400:4051:1:2::1,https://example/5
        2024/05/22 1:24,Unknown,26.2,127.7,1,1,1,1,1,Tokyo,10.0.0.1,8.8.8.8,https://example/6
    """.trimIndent()

    @Test
    fun parsesOoklaJapaneseCsvAndGuessesCarrier() {
        val r = CsvIO.parse(ooklaJa)
        assertEquals(0, r.skipped)
        assertEquals(6, r.rows.size)
        assertEquals(listOf("au(KDDI)", "docomo", "楽天モバイル", "docomo", "Wi-Fi", "不明"), r.rows.map { it.carrier })
        assertEquals(listOf("5G", "4G(LTE)", "4G(LTE)", "4G(LTE)", "Wi-Fi", "不明"), r.rows.map { it.connType })
        assertEquals("OCN", r.rows[4].isp)
        assertEquals(123.456, r.rows[0].downloadMbps, 1e-9)
        assertEquals(12.0, r.rows[0].pingMs, 1e-9)
        assertEquals("Ookla Tokyo", r.rows[0].server)
        assertEquals(35.5, r.rows[0].lat!!, 1e-9)
        assertNotNull(CsvIO.parseDate("2026/11/24 5:11"))
        assertEquals("ookla:1234567890", CsvIO.resultIdFromUrl("https://www.speedtest.net/my-result/a/1234567890"))
        assertEquals("", CsvIO.resultIdFromUrl("https://www.speedtest.net/my-result/a/-1"))
    }

    @Test
    fun roundTripsOwnExport() {
        val src = CsvIO.parse(ooklaJa).rows
        val again = CsvIO.parse(CsvIO.export(src)).rows
        assertEquals(src.map { Triple(it.carrier, it.downloadMbps, it.sourceId) }, again.map { Triple(it.carrier, it.downloadMbps, it.sourceId) })
    }

    /** 実データでの確認（OOKLA_CSV にパスを渡したときだけ実行） */
    @Test
    fun realOoklaExportIfProvided() {
        val path = System.getenv("OOKLA_CSV") ?: return
        val r = CsvIO.parse(File(path).readText())
        println("rows=${r.rows.size} skipped=${r.skipped}")
        println(r.rows.groupingBy { it.carrier }.eachCount())
        println(r.rows.groupingBy { it.connType }.eachCount())
        println("unknown mobile=" + r.rows.count { it.carrier == "不明" })
        assertEquals(0, r.skipped)
        assertTrue(r.rows.all { it.lat != null })
        val withId = r.rows.filter { it.sourceId.isNotBlank() }
        println("withId=${withId.size} withoutId=${r.rows.size - withId.size}")
        assertEquals(withId.size, withId.map { it.sourceId }.toSet().size)
        // ID がない行も、日時(分)+下り+上り で一意であること（＝重複判定で誤って捨てない）
        assertEquals(r.rows.size, r.rows.map { Triple(it.timestamp / 60000, it.downloadMbps, it.uploadMbps) }.toSet().size)
    }
}
