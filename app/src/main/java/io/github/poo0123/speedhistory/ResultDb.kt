package io.github.poo0123.speedhistory

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Calendar

class ResultDb(context: Context, name: String = "speed_history.db") : SQLiteOpenHelper(context, name, null, 5) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE results (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                timestamp INTEGER NOT NULL,
                download REAL NOT NULL,
                upload REAL NOT NULL,
                ping REAL NOT NULL,
                jitter REAL NOT NULL DEFAULT 0,
                carrier TEXT NOT NULL DEFAULT '',
                conn_type TEXT NOT NULL DEFAULT '',
                isp TEXT NOT NULL DEFAULT '',
                server TEXT NOT NULL DEFAULT '',
                lat REAL,
                lon REAL,
                accuracy REAL,
                address TEXT NOT NULL DEFAULT '',
                memo TEXT NOT NULL DEFAULT '',
                source_id TEXT NOT NULL DEFAULT '',
                net_prefix TEXT NOT NULL DEFAULT '',
                base_carrier TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_results_ts ON results(timestamp)")
        db.execSQL("CREATE INDEX idx_results_carrier ON results(carrier)")
        db.execSQL("CREATE INDEX idx_results_source ON results(source_id)")
        createV3(db)
        createSimPool(db)
    }

    /**
     * v5: アドレス帯（CarrierGuess.poolOf）と SIM の対応。
     * parent は IP から分かる会社（au(KDDI) など）、sim はその帯を使う SIM（povo など）。
     * source は "device"（この端末の SIM から自動で記録）か "user"（手動で指定）。
     * 結果の base_carrier は SIM 名で置き換える前のキャリア（対応を消したら戻す）。
     */
    private fun createSimPool(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS sim_pool (pool TEXT PRIMARY KEY, sim TEXT NOT NULL, " +
                "parent TEXT NOT NULL, source TEXT NOT NULL)"
        )
    }

    /** v3: ネットワーク（IPの先頭部分）とキャリアの対応表 */
    private fun createV3(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_results_net ON results(net_prefix)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS net_map (prefix TEXT PRIMARY KEY, org TEXT NOT NULL DEFAULT '', " +
                "carrier TEXT NOT NULL DEFAULT '', source TEXT NOT NULL DEFAULT '')"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE results ADD COLUMN source_id TEXT NOT NULL DEFAULT ''")
            db.execSQL("CREATE INDEX idx_results_source ON results(source_id)")
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE results ADD COLUMN net_prefix TEXT NOT NULL DEFAULT ''")
            createV3(db)
        }
        if (oldVersion < 4) db.execSQL("ALTER TABLE results ADD COLUMN base_carrier TEXT NOT NULL DEFAULT ''")
        if (oldVersion < 5) {
            // v4 の「期間でサブブランドにする」ルールは SIM のアドレス帯での判別に置き換えたので、元のキャリアに戻す
            db.execSQL("UPDATE results SET carrier=base_carrier, base_carrier='' WHERE base_carrier<>''")
            db.execSQL("DROP TABLE IF EXISTS brand_rule")
            createSimPool(db)
        }
    }

    /**
     * まとめて追加。既にある結果（＝重複）は追加しない。
     * ・結果ID(source_id)があれば、同じIDの行があれば重複
     * ・どちらかにIDがない場合は「同じ日時(分)・同じ下り/上り速度」なら重複
     * 同じファイル内の重複も、先に入れた行と照合されるので1件だけ残る。
     */
    fun insertAll(list: List<SpeedResult>): Int {
        val db = writableDatabase
        var n = 0
        db.beginTransaction()
        try {
            for (r in list) {
                val dupById = r.sourceId.isNotBlank() && db.rawQuery(
                    "SELECT 1 FROM results WHERE source_id=? LIMIT 1", arrayOf(r.sourceId)
                ).use { it.moveToFirst() }
                val dupByValue = !dupById && db.rawQuery(
                    "SELECT 1 FROM results WHERE timestamp/60000=?/60000 AND ABS(download-?)<0.01 AND ABS(upload-?)<0.01 " +
                        "AND (source_id='' OR ?='' OR source_id=?) LIMIT 1",
                    arrayOf(r.timestamp.toString(), r.downloadMbps.toString(), r.uploadMbps.toString(), r.sourceId, r.sourceId)
                ).use { it.moveToFirst() }
                if (!dupById && !dupByValue && db.insert("results", null, r.toValues()) > 0) n++
                else if (r.netPrefix.isNotBlank()) {
                    // 既にある行（古い版で取り込んだもの）にネットワーク情報だけ補う
                    db.execSQL(
                        "UPDATE results SET net_prefix=? WHERE net_prefix='' AND " +
                            (if (dupById) "source_id=?" else "timestamp/60000=?/60000"),
                        arrayOf(r.netPrefix, if (dupById) r.sourceId else r.timestamp.toString())
                    )
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return n
    }

    /** 住所が未設定で位置情報がある行（住所の自動補完用） */
    fun missingAddress(limit: Int): List<SpeedResult> =
        readableDatabase.rawQuery(
            "SELECT * FROM results WHERE address='' AND lat IS NOT NULL AND lon IS NOT NULL ORDER BY timestamp DESC LIMIT $limit", null
        ).use { c -> buildList { while (c.moveToNext()) add(c.toResult()) } }

    fun updateAddress(id: Long, address: String) {
        writableDatabase.update("results", ContentValues().apply { put("address", address) }, "id=?", arrayOf(id.toString()))
    }

    fun updateMemo(id: Long, memo: String) {
        writableDatabase.update("results", ContentValues().apply { put("memo", memo) }, "id=?", arrayOf(id.toString()))
    }

    /** 手動でキャリアを決めた行は、サブブランドのルールの対象から外す（base_carrier を空に） */
    fun updateCarrier(id: Long, carrier: String) {
        writableDatabase.update("results", ContentValues().apply { put("carrier", carrier); put("base_carrier", "") }, "id=?", arrayOf(id.toString()))
    }

    // ---------------------------------------------------------------- SIM（アドレス帯）の判別

    data class SimPool(val pool: String, val sim: String, val parent: String, val source: String)

    fun simPools(): List<SimPool> = readableDatabase.rawQuery("SELECT pool, sim, parent, source FROM sim_pool", null)
        .use { c -> buildList { while (c.moveToNext()) add(SimPool(c.getString(0), c.getString(1), c.getString(2), c.getString(3))) } }

    fun saveSimPool(p: SimPool) {
        writableDatabase.insertWithOnConflict("sim_pool", null, ContentValues().apply {
            put("pool", p.pool); put("sim", p.sim); put("parent", p.parent); put("source", p.source)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteSimPool(pool: String) {
        writableDatabase.delete("sim_pool", "pool=?", arrayOf(pool))
    }

    /**
     * この端末の SIM から分かったアドレス帯を記録する。手動で決めた帯は上書きしない。
     * 戻り値：新しく記録した・変わった帯があったか
     */
    fun learnDevicePools(seen: List<SimPool>): Boolean {
        val known = simPools().associateBy { it.pool }
        var changed = false
        for (p in seen) {
            val old = known[p.pool]
            if (old?.source == "user" || (old != null && old.sim == p.sim && old.parent == p.parent)) continue
            saveSimPool(p.copy(source = "device"))
            changed = true
        }
        return changed
    }

    private class MobileRow(val id: Long, val timestamp: Long, val pool: String, val prefix: String, val carrier: String, val baseCarrier: String)

    private fun mobileRows(): List<MobileRow> = readableDatabase.rawQuery(
        "SELECT id, timestamp, net_prefix, carrier, base_carrier FROM results WHERE net_prefix<>'' AND $mobileOnly", null
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                val prefix = c.getString(2)
                add(MobileRow(c.getLong(0), c.getLong(1), CarrierGuess.poolOf(prefix), prefix, c.getString(3), c.getString(4)))
            }
        }
    }

    /**
     * アドレス帯と SIM の対応をすべて当て直す。いったん元のキャリアに戻してから、
     * 対応のある帯で IP から判定した会社（parent）のままの結果を SIM 名にする。
     * ネットワーク単位で手で決めた対応（net_map の user）は当て直したうえで優先し、1件ずつ手で変えた結果もそのまま。
     * 戻り値：SIM 名で表示している結果の件数
     */
    fun applySimPools(): Int {
        val db = writableDatabase
        val pools = simPools().associateBy { it.pool }
        val userPrefixes = netMaps().filter { it.source == "user" }.map { it.prefix }.toSet()
        var n = 0
        db.beginTransaction()
        try {
            db.execSQL("UPDATE results SET carrier=base_carrier, base_carrier='' WHERE base_carrier<>''")
            applyNetMaps()
            db.compileStatement("UPDATE results SET base_carrier=carrier, carrier=? WHERE id=?").use { st ->
                for (row in mobileRows()) {
                    val rule = pools[row.pool] ?: continue
                    if (row.prefix in userPrefixes || row.carrier != rule.parent || rule.sim == rule.parent) continue
                    st.bindString(1, rule.sim); st.bindLong(2, row.id)
                    st.executeUpdateDelete()
                    n++
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return n
    }

    /** アドレス帯ごとの集計（設定画面の一覧用）。parent は SIM 名で置き換える前のキャリア */
    data class PoolStat(val pool: String, val parent: String, val shown: String, val count: Int, val firstMs: Long, val lastMs: Long)

    fun poolStats(): List<PoolStat> = mobileRows().filter { it.pool.isNotEmpty() }.groupBy { it.pool }.map { (pool, rows) ->
        PoolStat(
            pool = pool,
            parent = rows.groupingBy { it.baseCarrier.ifBlank { it.carrier } }.eachCount().maxBy { it.value }.key,
            shown = rows.groupingBy { it.carrier }.eachCount().maxBy { it.value }.key,
            count = rows.size,
            firstMs = rows.minOf { it.timestamp },
            lastMs = rows.maxOf { it.timestamp },
        )
    }.sortedWith(compareBy<PoolStat> { it.parent }.thenByDescending { it.count })

    /** 1件の結果の、SIM 名で置き換える前のキャリア */
    fun baseCarrierOf(id: Long): String = readableDatabase.rawQuery(
        "SELECT CASE WHEN base_carrier<>'' THEN base_carrier ELSE carrier END FROM results WHERE id=?", arrayOf(id.toString())
    ).use { if (it.moveToFirst()) it.getString(0) else "" }

    // ---------------------------------------------------------------- ネットワークとキャリアの対応

    data class NetMap(val prefix: String, val org: String, val carrier: String, val source: String)

    private val mobileOnly = "conn_type NOT IN ('Wi-Fi','有線')"

    /** キャリアが「不明」のモバイル回線の結果に出てくるネットワーク */
    fun unknownPrefixes(): List<String> = readableDatabase.rawQuery(
        "SELECT DISTINCT net_prefix FROM results WHERE carrier='不明' AND net_prefix<>'' AND $mobileOnly", null
    ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    fun netMaps(): List<NetMap> = readableDatabase.rawQuery("SELECT prefix, org, carrier, source FROM net_map", null)
        .use { c -> buildList { while (c.moveToNext()) add(NetMap(c.getString(0), c.getString(1), c.getString(2), c.getString(3))) } }

    fun saveNetMap(m: NetMap) {
        writableDatabase.insertWithOnConflict("net_map", null, ContentValues().apply {
            put("prefix", m.prefix); put("org", m.org); put("carrier", m.carrier); put("source", m.source)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** 同じネットワークのモバイル回線の結果数 */
    fun countByPrefix(prefix: String): Int = readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM results WHERE net_prefix=? AND $mobileOnly", arrayOf(prefix)
    ).use { it.moveToFirst(); it.getInt(0) }

    /**
     * 対応表をモバイル回線の結果に反映する。
     * ユーザーが決めたもの(source=user)は上書き、調べた結果(rdap)は「不明」の行だけ埋める。
     * 戻り値：更新した行数
     */
    fun applyNetMaps(): Int {
        val db = writableDatabase
        var n = 0
        for (m in netMaps()) {
            if (m.carrier.isBlank()) continue
            val user = m.source == "user"
            val cond = if (user) "" else " AND carrier='不明'"
            // 調べた結果を「回線の種類が不明」の行に当てるときは、大手4社以外なら固定回線（Wi-Fi）とみなす
            val forUnknownConn = if (user || m.carrier in CarrierGuess.MAJOR || m.carrier == CarrierGuess.UNKNOWN) m.carrier else CarrierGuess.WIFI
            for ((carrier, connCond) in listOf(m.carrier to "conn_type<>'不明'", forUnknownConn to "conn_type='不明'")) {
                db.compileStatement(
                    "UPDATE results SET carrier=?, base_carrier='', isp=CASE WHEN isp='' THEN ? ELSE isp END " +
                        "WHERE net_prefix=? AND $mobileOnly AND $connCond$cond AND carrier<>?"
                ).use { st ->
                    st.bindString(1, carrier); st.bindString(2, m.org); st.bindString(3, m.prefix); st.bindString(4, carrier)
                    n += st.executeUpdateDelete()
                }
            }
        }
        return n
    }

    fun deleteAll() {
        writableDatabase.delete("results", null, null)
    }

    fun delete(id: Long) {
        writableDatabase.delete("results", "id=?", arrayOf(id.toString()))
    }

    fun count(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM results", null).use {
        it.moveToFirst(); it.getInt(0)
    }

    /** キャリア名と件数（件数の多い順） */
    fun carrierCounts(): List<Pair<String, Int>> = counts("carrier")
    fun connTypeCounts(): List<Pair<String, Int>> = counts("conn_type")

    private fun counts(col: String): List<Pair<String, Int>> =
        readableDatabase.rawQuery(
            "SELECT $col, COUNT(*) c FROM results WHERE $col<>'' GROUP BY $col ORDER BY c DESC, $col",
            null
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0) to c.getInt(1)) } }

    fun query(f: HistoryFilter, now: Long = System.currentTimeMillis()): List<SpeedResult> {
        val where = mutableListOf<String>()
        val args = mutableListOf<String>()

        if (f.carriers.isNotEmpty()) {
            where += "carrier IN (${f.carriers.joinToString(",") { "?" }})"
            args += f.carriers
        }
        if (f.connTypes.isNotEmpty()) {
            where += "conn_type IN (${f.connTypes.joinToString(",") { "?" }})"
            args += f.connTypes
        }
        f.period.days?.let { days ->
            val cal = Calendar.getInstance().apply {
                timeInMillis = now
                set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                if (days > 0) add(Calendar.DAY_OF_YEAR, -days)
            }
            where += "timestamp >= ?"
            args += cal.timeInMillis.toString()
        }
        f.minDownloadMbps?.let {
            where += "download >= ?"
            args += it.toString()
        }
        if (f.onlyWithLocation) where += "lat IS NOT NULL AND lon IS NOT NULL"

        // キーワードは空白区切りでAND検索（キャリア・ISP・住所・メモ・接続種別・サーバー）
        f.keyword.trim().split(Regex("[\\s　]+")).filter { it.isNotEmpty() }.forEach { word ->
            val esc = "ESCAPE '\\'"
            where += "(carrier LIKE ? $esc OR isp LIKE ? $esc OR address LIKE ? $esc OR memo LIKE ? $esc OR conn_type LIKE ? $esc OR server LIKE ? $esc)"
            // % や _ を文字そのものとして検索する
            val like = "%" + word.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
            repeat(6) { args += like }
        }

        val sql = buildString {
            append("SELECT * FROM results")
            if (where.isNotEmpty()) append(" WHERE ").append(where.joinToString(" AND "))
            append(" ORDER BY ").append(f.sort.sql).append(", id DESC")
        }
        return readableDatabase.rawQuery(sql, args.toTypedArray()).use { c ->
            buildList { while (c.moveToNext()) add(c.toResult()) }
        }
    }

    fun all(): List<SpeedResult> = query(HistoryFilter(sort = SortOrder.OLDEST))

    private fun SpeedResult.toValues() = ContentValues().apply {
        put("timestamp", timestamp)
        put("download", downloadMbps)
        put("upload", uploadMbps)
        put("ping", pingMs)
        put("jitter", jitterMs)
        put("carrier", carrier)
        put("conn_type", connType)
        put("isp", isp)
        put("server", server)
        if (lat != null) put("lat", lat) else putNull("lat")
        if (lon != null) put("lon", lon) else putNull("lon")
        if (accuracyM != null) put("accuracy", accuracyM) else putNull("accuracy")
        put("address", address)
        put("memo", memo)
        put("source_id", sourceId)
        put("net_prefix", netPrefix)
    }

    private fun Cursor.toResult(): SpeedResult {
        fun str(n: String) = getString(getColumnIndexOrThrow(n)) ?: ""
        fun dbl(n: String) = getDouble(getColumnIndexOrThrow(n))
        fun dblOrNull(n: String) = getColumnIndexOrThrow(n).let { if (isNull(it)) null else getDouble(it) }
        return SpeedResult(
            id = getLong(getColumnIndexOrThrow("id")),
            timestamp = getLong(getColumnIndexOrThrow("timestamp")),
            downloadMbps = dbl("download"),
            uploadMbps = dbl("upload"),
            pingMs = dbl("ping"),
            jitterMs = dbl("jitter"),
            carrier = str("carrier"),
            connType = str("conn_type"),
            isp = str("isp"),
            server = str("server"),
            lat = dblOrNull("lat"),
            lon = dblOrNull("lon"),
            accuracyM = dblOrNull("accuracy")?.toFloat(),
            address = str("address"),
            memo = str("memo"),
            sourceId = str("source_id"),
            netPrefix = str("net_prefix"),
        )
    }
}
