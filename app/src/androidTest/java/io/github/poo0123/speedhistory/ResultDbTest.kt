package io.github.poo0123.speedhistory

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Calendar

/** 実機の SQLite で検索・重複除外・キャリア設定を確認する（本番とは別の DB ファイルを使う） */
@RunWith(AndroidJUnit4::class)
class ResultDbTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "test_results.db"
    private lateinit var db: ResultDb
    private val now = Calendar.getInstance().apply { set(2026, Calendar.NOVEMBER, 25, 12, 0, 0) }.timeInMillis
    private val day = 24 * 3600 * 1000L

    private fun row(
        daysAgo: Int, down: Double, carrier: String, conn: String = "5G", address: String = "",
        memo: String = "", sourceId: String = "", net: String = "", up: Double = 10.0,
    ) = SpeedResult(
        timestamp = now - daysAgo * day, downloadMbps = down, uploadMbps = up, pingMs = 20.0,
        carrier = carrier, connType = conn, address = address, memo = memo, sourceId = sourceId,
        netPrefix = net, lat = 35.68, lon = 139.76,
    )

    @Before
    fun setUp() {
        ctx.deleteDatabase(name)
        db = ResultDb(ctx, name)
        db.insertAll(
            listOf(
                row(0, 500.0, "docomo", address = "東京都見本区例町１丁目", sourceId = "ookla:1"),
                row(3, 50.0, "au(KDDI)", conn = "4G(LTE)", address = "大阪府架空市北区試験町", sourceId = "ookla:2"),
                row(10, 5.0, "楽天モバイル", address = "千葉県仮名市中央区", memo = "100%_満員電車", sourceId = "ookla:3"),
                row(40, 300.0, "Wi-Fi", conn = "Wi-Fi", address = "東京都試験区", sourceId = "ookla:4"),
                row(400, 30.0, "不明", net = "126.1.2.0/24", sourceId = ""),
                row(401, 31.0, "不明", net = "126.1.2.0/24", sourceId = ""),
            )
        )
    }

    @After
    fun tearDown() {
        db.close()
        ctx.deleteDatabase(name)
    }

    private fun q(f: HistoryFilter) = db.query(f, now)

    @Test
    fun duplicatesAreNeverInserted() {
        assertEquals(6, db.count())
        // 同じID、IDなしで同じ日時+速度、ファイル内の重複 → どれも追加されない
        val again = listOf(
            row(0, 500.0, "docomo", sourceId = "ookla:1"),
            row(400, 30.0, "不明"),
            row(1, 77.0, "docomo", sourceId = "ookla:9"),
            row(1, 77.0, "docomo", sourceId = "ookla:9"),
        )
        assertEquals(1, db.insertAll(again))
        assertEquals(7, db.count())
        // 同じ日時でも速度が違えば別の測定として残る
        assertEquals(1, db.insertAll(listOf(row(400, 99.0, "不明"))))
    }

    @Test
    fun filters() {
        assertEquals(6, q(HistoryFilter()).size)
        assertEquals(listOf("docomo"), q(HistoryFilter(carriers = setOf("docomo"))).map { it.carrier })
        assertEquals(2, q(HistoryFilter(carriers = setOf("docomo", "au(KDDI)"))).size)
        assertEquals(1, q(HistoryFilter(connTypes = setOf("4G(LTE)"))).size)
        assertEquals(1, q(HistoryFilter(period = Period.TODAY)).size)
        assertEquals(2, q(HistoryFilter(period = Period.WEEK)).size)
        assertEquals(3, q(HistoryFilter(period = Period.MONTH)).size)
        assertEquals(4, q(HistoryFilter(period = Period.YEAR)).size)
        assertEquals(2, q(HistoryFilter(minDownloadMbps = 300.0)).size)
        assertEquals(0, q(HistoryFilter(carriers = setOf("docomo"), connTypes = setOf("Wi-Fi"))).size)
    }

    @Test
    fun keywordSearch() {
        assertEquals(1, q(HistoryFilter(keyword = "例町")).size)
        assertEquals(2, q(HistoryFilter(keyword = "東京都")).size)
        assertEquals(1, q(HistoryFilter(keyword = "東京都　試験区")).size)      // 全角スペースでAND
        assertEquals(1, q(HistoryFilter(keyword = "試験町 KDDI")).size)
        assertEquals(1, q(HistoryFilter(keyword = "満員")).size)            // メモ
        assertEquals(1, q(HistoryFilter(keyword = "100%")).size)            // % は文字として扱う
        assertEquals(1, q(HistoryFilter(keyword = "%_")).size)
        assertEquals(1, q(HistoryFilter(keyword = "_")).size)               // "_" はメモの1件だけに一致
        assertEquals(0, q(HistoryFilter(keyword = "存在しない地名")).size)
    }

    @Test
    fun sortOrders() {
        assertEquals(500.0, q(HistoryFilter(sort = SortOrder.FASTEST)).first().downloadMbps, 0.0)
        assertEquals(5.0, q(HistoryFilter(sort = SortOrder.SLOWEST)).first().downloadMbps, 0.0)
        assertEquals("docomo", q(HistoryFilter(sort = SortOrder.NEWEST)).first().carrier)
        assertEquals(31.0, q(HistoryFilter(sort = SortOrder.OLDEST)).first().downloadMbps, 0.0)
    }

    @Test
    fun carrierMappingsApplyToSameNetwork() {
        assertEquals(listOf("126.1.2.0/24"), db.unknownPrefixes())
        assertEquals(2, db.countByPrefix("126.1.2.0/24"))
        // 調べた結果（rdap）は「不明」の行だけ埋める
        db.saveNetMap(ResultDb.NetMap("126.1.2.0/24", "SoftBank", "SoftBank", "rdap"))
        assertEquals(2, db.applyNetMaps())
        assertEquals(2, q(HistoryFilter(carriers = setOf("SoftBank"))).size)
        assertTrue(db.unknownPrefixes().isEmpty())
        // ユーザーが決めたものは上書きする
        db.saveNetMap(ResultDb.NetMap("126.1.2.0/24", "", "LINEMO", "user"))
        assertEquals(2, db.applyNetMaps())
        assertEquals(2, q(HistoryFilter(carriers = setOf("LINEMO"))).size)
        // 後から取り込んだ同じネットワークの結果にも適用される
        db.insertAll(listOf(row(5, 40.0, "不明", net = "126.1.2.0/24", sourceId = "ookla:50")))
        db.applyNetMaps()
        assertEquals(3, q(HistoryFilter(carriers = setOf("LINEMO"))).size)
        // Wi-Fi の結果は対象外
        assertEquals(1, q(HistoryFilter(carriers = setOf("Wi-Fi"))).size)
    }

    @Test
    fun lookupResultsRespectUnknownConnectionType() {
        db.insertAll(listOf(
            row(6, 70.0, "不明", conn = "不明", net = "114.177.1.0/24", sourceId = "ookla:60"),
            row(7, 71.0, "不明", conn = "5G", net = "114.177.1.0/24", sourceId = "ookla:61"),
        ))
        db.saveNetMap(ResultDb.NetMap("114.177.1.0/24", "Open Computer Network", "Open Computer Network", "rdap"))
        db.applyNetMaps()
        val rows = q(HistoryFilter()).filter { it.netPrefix == "114.177.1.0/24" }.associate { it.connType to it.carrier }
        assertEquals("Wi-Fi", rows["不明"])                       // 種類不明＋固定回線事業者 → Wi-Fi
        assertEquals("Open Computer Network", rows["5G"])         // モバイル回線なら事業者名
    }

    @Test
    fun reimportBackfillsNetworkOnOldRows() {
        db.insertAll(listOf(row(20, 60.0, "docomo", sourceId = "ookla:70")))
        assertEquals("", q(HistoryFilter(keyword = "")).first { it.sourceId == "ookla:70" }.netPrefix)
        assertEquals(0, db.insertAll(listOf(row(20, 60.0, "docomo", sourceId = "ookla:70", net = "49.97.1.0/24"))))
        assertEquals("49.97.1.0/24", q(HistoryFilter()).first { it.sourceId == "ookla:70" }.netPrefix)
    }

    @Test
    fun editAndDelete() {
        val r = q(HistoryFilter(carriers = setOf("docomo"))).single()
        db.updateMemo(r.id, "テストメモ")
        db.updateCarrier(r.id, "ahamo")
        db.updateAddress(r.id, "東京都千代田区")
        val e = q(HistoryFilter(keyword = "テストメモ")).single()
        assertEquals("ahamo", e.carrier)
        assertEquals("東京都千代田区", e.address)
        db.delete(r.id)
        assertEquals(5, db.count())
        db.deleteAll()
        assertEquals(0, db.count())
    }
}
