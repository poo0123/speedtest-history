package io.github.poo0123.speedhistory

import java.text.SimpleDateFormat
import java.util.Locale

/**
 * CSV の書き出し・取り込み。
 * 取り込みはヘッダー名で列を判定するので、このアプリの書き出し形式のほか
 * Ookla Speedtest の CSV（Date, ConnType, Lat, Lon, Download, Upload, Latency ...）も読める。
 */
object CsvIO {
    private val HEADER = listOf(
        "datetime", "download_mbps", "upload_mbps", "ping_ms", "jitter_ms",
        "carrier", "conn_type", "isp", "server", "lat", "lon", "address", "memo", "source_id", "net_prefix"
    )
    private val OUT_FMT get() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    fun export(list: List<SpeedResult>): String = buildString {
        append('\uFEFF') // Excel で文字化けしないよう BOM を付ける
        appendLine(HEADER.joinToString(","))
        for (r in list) {
            appendLine(
                listOf(
                    OUT_FMT.format(r.timestamp),
                    "%.3f".format(Locale.US, r.downloadMbps),
                    "%.3f".format(Locale.US, r.uploadMbps),
                    "%.1f".format(Locale.US, r.pingMs),
                    "%.1f".format(Locale.US, r.jitterMs),
                    r.carrier, r.connType, r.isp, r.server,
                    r.lat?.toString() ?: "", r.lon?.toString() ?: "",
                    r.address, r.memo, r.sourceId, r.netPrefix
                ).joinToString(",") { escape(it) }
            )
        }
    }

    private fun escape(s: String): String =
        if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + s.replace("\"", "\"\"") + "\"" else s

    data class ImportResult(val rows: List<SpeedResult>, val skipped: Int)

    fun parse(text: String): ImportResult {
        val records = splitRecords(text.removePrefix("\uFEFF"))
        if (records.isEmpty()) return ImportResult(emptyList(), 0)
        val header = records.first().map { it.trim().lowercase(Locale.US).replace(" ", "_") }
        fun col(vararg names: String): Int = names.firstNotNullOfOrNull { n -> header.indexOf(n).takeIf { it >= 0 } } ?: -1

        val iDate = col("datetime", "date", "timestamp", "日時", "日付", "time")
        val iDown = col("download_mbps", "download", "down", "下り", "ダウンロード速度")
        val iUp = col("upload_mbps", "upload", "up", "上り", "アップロード速度")
        val iPing = col("ping_ms", "ping", "latency", "idle_latency", "レイテンシ")
        val iJitter = col("jitter_ms", "jitter", "ジッター")
        val iCarrier = col("carrier", "キャリア", "operator", "isp_name")
        val iConn = col("conn_type", "conntype", "connection_type", "network", "接続", "接続タイプ")
        val iIsp = col("isp", "provider", "プロバイダ")
        val iServer = col("server", "servername", "server_name", "サーバー")
        val iLat = col("lat", "latitude", "緯度")
        val iLon = col("lon", "lng", "longitude", "経度")
        val iAddr = col("address", "住所", "location")
        val iMemo = col("memo", "メモ", "note")
        val iSource = col("source_id")
        val iUrl = col("url", "結果url")
        val iExtIp = col("externalip", "external_ip", "外部_ip", "外部ip")
        val iNet = col("net_prefix")
        val isOokla = iExtIp >= 0 && iCarrier < 0

        val out = mutableListOf<SpeedResult>()
        var skipped = 0
        for (rec in records.drop(1)) {
            if (rec.all { it.isBlank() }) continue
            fun get(i: Int) = if (i in rec.indices) rec[i].trim() else ""
            val ts = parseDate(get(iDate))
            val down = get(iDown).replace(",", "").toDoubleOrNull()
            val up = get(iUp).replace(",", "").toDoubleOrNull()
            if (ts == null || down == null || up == null) { skipped++; continue }
            val conn = normalizeConn(get(iConn))
            var isp = get(iIsp)
            var carrier = get(iCarrier)
            val extIp = get(iExtIp)
            val net = get(iNet).ifBlank { CarrierGuess.prefixOf(extIp) }
            if (carrier.isBlank()) {
                // キャリア列がない（Ookla 形式）→ 外部IPから判定。Wi-Fi は「Wi-Fi」に統一し回線事業者名を残す。
                // 表で分からないモバイル回線は「不明」にしておき、取り込み後に CarrierResolver が調べる。
                val org = CarrierGuess.orgFor(extIp)
                if (isp.isBlank()) isp = org.orEmpty()
                carrier = CarrierGuess.carrierFor(conn, org)
            }
            out += SpeedResult(
                timestamp = ts,
                downloadMbps = down,
                uploadMbps = up,
                pingMs = get(iPing).toDoubleOrNull() ?: 0.0,
                jitterMs = get(iJitter).toDoubleOrNull() ?: 0.0,
                carrier = carrier,
                connType = conn,
                isp = isp,
                server = get(iServer).let { if (isOokla && it.isNotBlank()) "Ookla $it" else it },
                lat = get(iLat).toDoubleOrNull()?.takeIf { it != 0.0 },
                lon = get(iLon).toDoubleOrNull()?.takeIf { it != 0.0 },
                address = get(iAddr),
                memo = get(iMemo),
                sourceId = get(iSource).ifBlank { resultIdFromUrl(get(iUrl)) },
                netPrefix = net,
            )
        }
        // 同じファイル内で複数行が同じIDを持つ場合は信頼できないので、そのIDは使わない（日時+速度で重複判定）
        val idCount = out.groupingBy { it.sourceId }.eachCount()
        val rows = out.map { if (it.sourceId.isNotBlank() && idCount.getValue(it.sourceId) > 1) it.copy(sourceId = "") else it }
        return ImportResult(rows, skipped)
    }

    /** https://www.speedtest.net/my-result/a/1234567890 → "ookla:1234567890" */
    fun resultIdFromUrl(url: String): String {
        if (url.isBlank()) return ""
        val id = url.trimEnd('/').substringAfterLast('/')
        if (!url.contains("speedtest.net")) return url
        // 未送信の結果は "/a/-1" のような仮IDになるので、正の数のときだけ結果IDとして使う
        return if ((id.toLongOrNull() ?: 0L) > 0L) "ookla:$id" else ""
    }

    private fun normalizeConn(s: String): String = when (s.lowercase(Locale.US)) {
        "", "unknown", "不明" -> "不明"
        "wifi", "wi-fi", "wlan" -> "Wi-Fi"
        "ethernet", "wired", "lan", "有線" -> "有線"
        "lte", "4g", "4g(lte)", "lte-a" -> "4G(LTE)"
        "5g", "nr", "5g nsa", "5g sa", "5g(nsa)", "5g(sa)" -> "5G"
        "3g", "hspa", "hspa+", "umts", "wcdma" -> "3G"
        "2g", "edge", "gprs" -> "2G"
        "cell", "mobile", "cellular" -> "モバイル"
        else -> s
    }

    private val DATE_PATTERNS = listOf(
        "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd'T'HH:mm:ss", "yyyy/MM/dd HH:mm:ss", "yyyy/MM/dd HH:mm",
        "yyyy-MM-dd HH:mm", "yyyy/M/d H:mm:ss", "yyyy/M/d H:mm", "M/d/yyyy H:mm:ss", "M/d/yyyy H:mm",
        "M/d/yyyy h:mm:ss a", "M/d/yyyy h:mm a", "yyyy-MM-dd", "yyyy/MM/dd"
    )

    fun parseDate(s: String): Long? {
        if (s.isBlank()) return null
        s.toLongOrNull()?.let { return if (it < 100_000_000_000L) it * 1000 else it } // UNIX秒/ミリ秒
        val clean = s.replace(Regex("(\\.\\d+)?(Z|[+-]\\d{2}:?\\d{2})$"), "")
        for (p in DATE_PATTERNS) {
            try {
                val f = SimpleDateFormat(p, Locale.US).apply { isLenient = false }
                return f.parse(clean)?.time ?: continue
            } catch (_: Exception) {
            }
        }
        return null
    }

    /** RFC4180 風の CSV 分割（ダブルクォート内のカンマ・改行に対応） */
    private fun splitRecords(text: String): List<List<String>> {
        val records = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val cell = StringBuilder()
        var inQuote = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (inQuote) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') { cell.append('"'); i++ } else inQuote = false
                } else cell.append(ch)
            } else when (ch) {
                '"' -> inQuote = true
                ',' -> { row += cell.toString(); cell.clear() }
                '\r' -> {}
                '\n' -> { row += cell.toString(); cell.clear(); records += row; row = mutableListOf() }
                else -> cell.append(ch)
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) { row += cell.toString(); records += row }
        return records
    }
}
