package io.github.poo0123.speedhistory

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** SIM のアドレス帯（au と povo など）での振り分けと、古い版の DB からの更新を確認する */
@RunWith(AndroidJUnit4::class)
class SimPoolTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "test_sim_pool.db"
    private lateinit var db: ResultDb

    private val auPool = "2001:268:9000::/36"
    private val otherPool = "2001:268:e000::/36"

    private fun row(id: String, net: String, carrier: String = CarrierGuess.KDDI, conn: String = "5G") = SpeedResult(
        timestamp = 1_760_000_000_000L + id.hashCode(), downloadMbps = 100.0 + id.length, uploadMbps = 10.0, pingMs = 20.0,
        carrier = carrier, connType = conn, sourceId = id, netPrefix = net,
    )

    private fun carriers() = db.query(HistoryFilter(sort = SortOrder.OLDEST)).associate { it.sourceId to it.carrier }

    @Before
    fun setUp() {
        ctx.deleteDatabase(name)
        db = ResultDb(ctx, name)
        db.insertAll(listOf(
            row("au1", "2001:268:9a01::/48"),
            row("au2", "2001:268:9a02::/48"),
            row("po1", "2001:268:e001::/48"),
            row("po2", "2001:268:e002::/48"),
            row("wifi", "2001:268:e001::/48", carrier = CarrierGuess.WIFI, conn = "Wi-Fi"),
            row("dcm", "240a:61:1001::/48", carrier = CarrierGuess.DOCOMO),
        ))
    }

    @After
    fun tearDown() {
        db.close()
        ctx.deleteDatabase(name)
    }

    @Test
    fun devicePoolsSplitSameCarrierBySim() {
        val seen = listOf(
            ResultDb.SimPool(otherPool, "povo", CarrierGuess.KDDI, "device"),
            ResultDb.SimPool(auPool, CarrierGuess.KDDI, CarrierGuess.KDDI, "device"),
        )
        assertTrue(db.learnDevicePools(seen))
        assertFalse(db.learnDevicePools(seen)) // 同じ内容なら記録し直さない
        assertEquals(2, db.applySimPools())
        assertEquals(
            mapOf("au1" to "au(KDDI)", "au2" to "au(KDDI)", "po1" to "povo", "po2" to "povo", "wifi" to "Wi-Fi", "dcm" to "docomo"),
            carriers(),
        )
        // 何度当て直しても同じ。後から取り込んだ同じ帯の結果にも当たる
        db.insertAll(listOf(row("po3", "2001:268:e003::/48")))
        assertEquals(3, db.applySimPools())
        assertEquals("povo", carriers()["po3"])
        assertEquals(3, db.query(HistoryFilter(carriers = setOf("povo"))).size)
    }

    @Test
    fun userChoiceWinsAndRemovingRestores() {
        db.saveSimPool(ResultDb.SimPool(otherPool, "UQ mobile", CarrierGuess.KDDI, "user"))
        db.applySimPools()
        // この端末の SIM から分かった内容でも、手で決めた帯は上書きしない
        assertFalse(db.learnDevicePools(listOf(ResultDb.SimPool(otherPool, "povo", CarrierGuess.KDDI, "device"))))
        db.applySimPools()
        assertEquals("UQ mobile", carriers()["po1"])
        db.deleteSimPool(otherPool)
        assertEquals(0, db.applySimPools())
        assertEquals("au(KDDI)", carriers()["po1"])
    }

    @Test
    fun manualChoicesAreKept() {
        db.saveSimPool(ResultDb.SimPool(otherPool, "povo", CarrierGuess.KDDI, "user"))
        // 1件だけ手で変えた結果
        val po2 = db.query(HistoryFilter()).first { it.sourceId == "po2" }
        db.updateCarrier(po2.id, "LINEMO")
        // ネットワーク単位で手で決めた結果
        db.saveNetMap(ResultDb.NetMap("2001:268:e001::/48", "", CarrierGuess.KDDI, "user"))
        db.applySimPools()
        assertEquals("LINEMO", carriers()["po2"])
        assertEquals("au(KDDI)", carriers()["po1"])
        assertEquals(2, db.poolStats().single { it.pool == otherPool }.count) // Wi-Fi の結果は帯の集計に入らない
    }

    @Test
    fun upgradesVersion4DatabaseAndDropsPeriodRules() {
        val oldName = "test_v4.db"
        ctx.deleteDatabase(oldName)
        SQLiteDatabase.openOrCreateDatabase(ctx.getDatabasePath(oldName), null).use { raw ->
            raw.execSQL(
                "CREATE TABLE results (id INTEGER PRIMARY KEY AUTOINCREMENT, timestamp INTEGER NOT NULL, download REAL NOT NULL, " +
                    "upload REAL NOT NULL, ping REAL NOT NULL, jitter REAL NOT NULL DEFAULT 0, carrier TEXT NOT NULL DEFAULT '', " +
                    "conn_type TEXT NOT NULL DEFAULT '', isp TEXT NOT NULL DEFAULT '', server TEXT NOT NULL DEFAULT '', lat REAL, lon REAL, " +
                    "accuracy REAL, address TEXT NOT NULL DEFAULT '', memo TEXT NOT NULL DEFAULT '', source_id TEXT NOT NULL DEFAULT '', " +
                    "net_prefix TEXT NOT NULL DEFAULT '', base_carrier TEXT NOT NULL DEFAULT '')"
            )
            raw.execSQL("CREATE TABLE net_map (prefix TEXT PRIMARY KEY, org TEXT NOT NULL DEFAULT '', carrier TEXT NOT NULL DEFAULT '', source TEXT NOT NULL DEFAULT '')")
            raw.execSQL("CREATE TABLE brand_rule (id INTEGER PRIMARY KEY AUTOINCREMENT, parent TEXT NOT NULL, brand TEXT NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL)")
            raw.execSQL("INSERT INTO brand_rule (parent, brand, start_ms, end_ms) VALUES ('au(KDDI)', 'povo', 0, 9223372036854775807)")
            raw.execSQL("INSERT INTO results (timestamp, download, upload, ping, carrier, conn_type, source_id, net_prefix, base_carrier) " +
                "VALUES (1760000000000, 50, 5, 30, 'povo', '5G', 'ookla:1', '2001:268:e001::/48', 'au(KDDI)')")
            raw.version = 4
        }
        ResultDb(ctx, oldName).use { up ->
            assertEquals("au(KDDI)", up.query(HistoryFilter()).single().carrier)
            assertTrue(up.simPools().isEmpty())
            up.saveSimPool(ResultDb.SimPool(otherPool, "povo", CarrierGuess.KDDI, "user"))
            assertEquals(1, up.applySimPools())
            up.readableDatabase.rawQuery("SELECT name FROM sqlite_master WHERE name='brand_rule'", null).use { assertEquals(0, it.count) }
        }
        ctx.deleteDatabase(oldName)
    }

    @Test
    fun upgradesVersion2Database() {
        val oldName = "test_v2.db"
        ctx.deleteDatabase(oldName)
        SQLiteDatabase.openOrCreateDatabase(ctx.getDatabasePath(oldName), null).use { raw ->
            raw.execSQL(
                "CREATE TABLE results (id INTEGER PRIMARY KEY AUTOINCREMENT, timestamp INTEGER NOT NULL, download REAL NOT NULL, " +
                    "upload REAL NOT NULL, ping REAL NOT NULL, jitter REAL NOT NULL DEFAULT 0, carrier TEXT NOT NULL DEFAULT '', " +
                    "conn_type TEXT NOT NULL DEFAULT '', isp TEXT NOT NULL DEFAULT '', server TEXT NOT NULL DEFAULT '', lat REAL, lon REAL, " +
                    "accuracy REAL, address TEXT NOT NULL DEFAULT '', memo TEXT NOT NULL DEFAULT '', source_id TEXT NOT NULL DEFAULT '')"
            )
            raw.execSQL("INSERT INTO results (timestamp, download, upload, ping, carrier, conn_type, source_id) VALUES (1760000000000, 50, 5, 30, 'au(KDDI)', '5G', 'ookla:1')")
            raw.version = 2
        }
        ResultDb(ctx, oldName).use { up ->
            assertEquals(1, up.count())
            assertEquals(0, up.applySimPools())
            assertTrue(up.netMaps().isEmpty())
            assertTrue(up.poolStats().isEmpty()) // ネットワーク情報のない古い行は帯の集計に出ない
        }
        ctx.deleteDatabase(oldName)
    }
}

