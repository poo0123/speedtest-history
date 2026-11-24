package io.github.poo0123.speedhistory

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Calendar

/** サブブランドの期間ルールと、古い版の DB からの更新を確認する */
@RunWith(AndroidJUnit4::class)
class BrandRuleTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "test_brand.db"
    private lateinit var db: ResultDb

    private fun t(y: Int, m: Int, d: Int) = Calendar.getInstance().apply { clear(); set(y, m - 1, d, 12, 0, 0) }.timeInMillis
    private fun day(y: Int, m: Int, d: Int) = Calendar.getInstance().apply { clear(); set(y, m - 1, d, 0, 0, 0) }.timeInMillis
    private fun row(ts: Long, carrier: String, id: String) = SpeedResult(
        timestamp = ts, downloadMbps = 100.0, uploadMbps = 10.0, pingMs = 20.0, carrier = carrier, connType = "5G", sourceId = id,
    )
    private fun carriers() = db.query(HistoryFilter(sort = SortOrder.OLDEST)).map { it.sourceId to it.carrier }.toMap()

    @Before
    fun setUp() {
        ctx.deleteDatabase(name)
        db = ResultDb(ctx, name)
        db.insertAll(listOf(
            row(t(2024, 12, 31), "au(KDDI)", "a"),
            row(t(2025, 1, 1), "au(KDDI)", "b"),
            row(t(2025, 6, 30), "au(KDDI)", "c"),
            row(t(2025, 7, 1), "au(KDDI)", "d"),
            row(t(2025, 3, 1), "docomo", "e"),
            row(t(2025, 3, 1), "Wi-Fi", "f"),
        ))
    }

    @After
    fun tearDown() {
        db.close()
        ctx.deleteDatabase(name)
    }

    @Test
    fun rulesApplyOnlyInsidePeriodAndParent() {
        // 2025/1/1〜2025/6/30 は povo（終了日はその日の終わりまで含む）
        db.addBrandRule(ResultDb.BrandRule(parent = "au(KDDI)", brand = "povo", startMs = day(2025, 1, 1), endMs = day(2025, 7, 1)))
        assertEquals(2, db.applyBrandRules())
        assertEquals(mapOf("a" to "au(KDDI)", "b" to "povo", "c" to "povo", "d" to "au(KDDI)", "e" to "docomo", "f" to "Wi-Fi"), carriers())
        // 今も使っている（終了なし）ルールを追加
        db.addBrandRule(ResultDb.BrandRule(parent = "docomo", brand = "ahamo", startMs = day(2025, 1, 1), endMs = Long.MAX_VALUE))
        assertEquals(3, db.applyBrandRules())
        assertEquals("ahamo", carriers()["e"])
        // 何度当て直しても結果は同じ
        assertEquals(3, db.applyBrandRules())
        assertEquals(1, db.query(HistoryFilter(carriers = setOf("ahamo"))).size)
    }

    @Test
    fun deletingRuleRestoresParentAndNewImportsFollowRules() {
        val id = db.addBrandRule(ResultDb.BrandRule(parent = "au(KDDI)", brand = "povo", startMs = day(2025, 1, 1), endMs = Long.MAX_VALUE))
        db.applyBrandRules()
        assertEquals(3, db.query(HistoryFilter(carriers = setOf("povo"))).size)
        // 後から取り込んだ結果にも当たる
        db.insertAll(listOf(row(t(2026, 1, 1), "au(KDDI)", "g")))
        db.applyBrandRules()
        assertEquals("povo", carriers()["g"])
        // ルールを消すと元の au(KDDI) に戻る
        db.deleteBrandRule(id)
        assertEquals(0, db.applyBrandRules())
        assertTrue(carriers().filterKeys { it in setOf("a", "b", "c", "d", "g") }.values.all { it == "au(KDDI)" })
    }

    @Test
    fun manualCarrierIsNotOverwritten() {
        db.addBrandRule(ResultDb.BrandRule(parent = "au(KDDI)", brand = "povo", startMs = day(2025, 1, 1), endMs = Long.MAX_VALUE))
        db.applyBrandRules()
        val c = db.query(HistoryFilter()).first { it.sourceId == "c" }
        db.updateCarrier(c.id, "UQ mobile")
        db.applyBrandRules()
        assertEquals("UQ mobile", carriers()["c"])
        assertEquals("povo", carriers()["b"])
    }

    @Test
    fun upgradesOldVersion2Database() {
        val oldName = "test_v2.db"
        ctx.deleteDatabase(oldName)
        // 古い版（v2: source_id まで）の DB を作る
        SQLiteDatabase.openOrCreateDatabase(ctx.getDatabasePath(oldName), null).use { raw ->
            raw.execSQL(
                "CREATE TABLE results (id INTEGER PRIMARY KEY AUTOINCREMENT, timestamp INTEGER NOT NULL, download REAL NOT NULL, " +
                    "upload REAL NOT NULL, ping REAL NOT NULL, jitter REAL NOT NULL DEFAULT 0, carrier TEXT NOT NULL DEFAULT '', " +
                    "conn_type TEXT NOT NULL DEFAULT '', isp TEXT NOT NULL DEFAULT '', server TEXT NOT NULL DEFAULT '', lat REAL, lon REAL, " +
                    "accuracy REAL, address TEXT NOT NULL DEFAULT '', memo TEXT NOT NULL DEFAULT '', source_id TEXT NOT NULL DEFAULT '')"
            )
            raw.execSQL("INSERT INTO results (timestamp, download, upload, ping, carrier, conn_type, source_id) VALUES (${t(2025, 2, 1)}, 50, 5, 30, 'au(KDDI)', '5G', 'ookla:1')")
            raw.version = 2
        }
        ResultDb(ctx, oldName).use { up ->
            assertEquals(1, up.count())
            up.addBrandRule(ResultDb.BrandRule(parent = "au(KDDI)", brand = "povo", startMs = day(2025, 1, 1), endMs = Long.MAX_VALUE))
            assertEquals(1, up.applyBrandRules())
            assertEquals("povo", up.query(HistoryFilter()).single().carrier)
            assertTrue(up.netMaps().isEmpty())
        }
        ctx.deleteDatabase(oldName)
    }
}
