package io.github.poo0123.speedhistory

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Calendar

class ResultDb(context: Context) : SQLiteOpenHelper(context, "speed_history.db", null, 2) {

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
                source_id TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_results_ts ON results(timestamp)")
        db.execSQL("CREATE INDEX idx_results_carrier ON results(carrier)")
        db.execSQL("CREATE INDEX idx_results_source ON results(source_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE results ADD COLUMN source_id TEXT NOT NULL DEFAULT ''")
            db.execSQL("CREATE INDEX idx_results_source ON results(source_id)")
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
            where += "(carrier LIKE ? OR isp LIKE ? OR address LIKE ? OR memo LIKE ? OR conn_type LIKE ? OR server LIKE ?)"
            val like = "%$word%"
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
        )
    }
}
