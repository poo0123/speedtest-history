package io.github.poo0123.speedhistory

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Calendar

class ResultDb(context: Context, name: String = "speed_history.db") : SQLiteOpenHelper(context, name, null, 4) {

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
                net_prefix TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_results_ts ON results(timestamp)")
        db.execSQL("CREATE INDEX idx_results_carrier ON results(carrier)")
        db.execSQL("CREATE INDEX idx_results_source ON results(source_id)")
        createV3(db)
        createV4(db)
    }

    /**
     * v4: サブブランド（povo・ahamo など）を期間で指定するルール。
     * IP では親会社（au・docomo など）までしか分からないため、使っていた期間をユーザーが指定する。
     * base_carrier はルールで置き換える前の元のキャリア（ルールを消したら戻す）。
     */
    private fun createV4(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE results ADD COLUMN base_carrier TEXT NOT NULL DEFAULT ''")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS brand_rule (id INTEGER PRIMARY KEY AUTOINCREMENT, parent TEXT NOT NULL, " +
                "brand TEXT NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL)"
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
        if (oldVersion < 4) createV4(db)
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

    // ---------------------------------------------------------------- サブブランドの期間ルール

    /** endMs = Long.MAX_VALUE は「今も使っている」 */
    data class BrandRule(val id: Long = 0, val parent: String, val brand: String, val startMs: Long, val endMs: Long)

    fun brandRules(): List<BrandRule> = readableDatabase.rawQuery(
        "SELECT id, parent, brand, start_ms, end_ms FROM brand_rule ORDER BY parent, start_ms", null
    ).use { c -> buildList { while (c.moveToNext()) add(BrandRule(c.getLong(0), c.getString(1), c.getString(2), c.getLong(3), c.getLong(4))) } }

    fun addBrandRule(r: BrandRule): Long = writableDatabase.insert("brand_rule", null, ContentValues().apply {
        put("parent", r.parent); put("brand", r.brand); put("start_ms", r.startMs); put("end_ms", r.endMs)
    })

    fun deleteBrandRule(id: Long) {
        writableDatabase.delete("brand_rule", "id=?", arrayOf(id.toString()))
    }

    /** 親キャリアの結果がある期間（最初と最後の測定日時）。ルール追加時の初期値に使う */
    fun dateRange(carrier: String): Pair<Long, Long>? = readableDatabase.rawQuery(
        "SELECT MIN(timestamp), MAX(timestamp), COUNT(*) FROM results WHERE carrier=? OR base_carrier=?", arrayOf(carrier, carrier)
    ).use { c -> if (c.moveToFirst() && c.getInt(2) > 0) c.getLong(0) to c.getLong(1) else null }

    /**
     * ルールをすべて当て直す。いったん元のキャリアに戻してから、期間に入る親キャリアの結果をサブブランド名にする。
     * 戻り値：サブブランドになっている結果の件数
     */
    fun applyBrandRules(): Int {
        val db = writableDatabase
        var n = 0
        db.beginTransaction()
        try {
            db.execSQL("UPDATE results SET carrier=base_carrier, base_carrier='' WHERE base_carrier<>''")
            for (r in brandRules()) {
                db.compileStatement(
                    "UPDATE results SET base_carrier=carrier, carrier=? WHERE carrier=? AND base_carrier='' AND timestamp>=? AND timestamp<?"
                ).use { st ->
                    st.bindString(1, r.brand); st.bindString(2, r.parent); st.bindLong(3, r.startMs); st.bindLong(4, r.endMs)
                    n += st.executeUpdateDelete()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return n
    }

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
