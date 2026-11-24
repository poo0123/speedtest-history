package io.github.poo0123.speedhistory

/** 1回分の計測結果。速度は Mbps、Ping/Jitter は ms。 */
data class SpeedResult(
    val id: Long = 0,
    val timestamp: Long,
    val downloadMbps: Double,
    val uploadMbps: Double,
    val pingMs: Double,
    val jitterMs: Double = 0.0,
    /** モバイル回線ならSIMのキャリア名、Wi-Fiなら回線事業者(ISP)名 */
    val carrier: String,
    /** Wi-Fi / 5G / 4G(LTE) / 3G など */
    val connType: String,
    val isp: String = "",
    val server: String = "",
    val lat: Double? = null,
    val lon: Double? = null,
    val accuracyM: Float? = null,
    val address: String = "",
    val memo: String = "",
    /** 取り込み元の結果ID（Ookla の結果URL末尾の番号など）。重複判定に使う */
    val sourceId: String = "",
    /** 測定時のネットワーク（外部IPの先頭部分。例 126.1.2.0/24）。キャリアの判定・手動設定に使う */
    val netPrefix: String = "",
) {
    val hasLocation: Boolean get() = lat != null && lon != null
}

enum class Metric(val label: String, val unit: String) {
    DOWNLOAD("下り", "Mbps"),
    UPLOAD("上り", "Mbps"),
    PING("Ping", "ms");

    fun valueOf(r: SpeedResult): Double = when (this) {
        DOWNLOAD -> r.downloadMbps
        UPLOAD -> r.uploadMbps
        PING -> r.pingMs
    }
}

enum class Period(val label: String, val days: Int?) {
    ALL("全期間", null),
    TODAY("今日", 0),
    WEEK("7日", 7),
    MONTH("30日", 30),
    YEAR("1年", 365),
}

enum class SortOrder(val label: String, val sql: String) {
    NEWEST("新しい順", "timestamp DESC"),
    OLDEST("古い順", "timestamp ASC"),
    FASTEST("下りが速い順", "download DESC"),
    SLOWEST("下りが遅い順", "download ASC"),
}

/** 履歴・地図で共通に使う検索条件 */
data class HistoryFilter(
    val keyword: String = "",
    val carriers: Set<String> = emptySet(),   // 空 = すべて
    val connTypes: Set<String> = emptySet(),  // 空 = すべて
    val period: Period = Period.ALL,
    val minDownloadMbps: Double? = null,
    val onlyWithLocation: Boolean = false,
    val sort: SortOrder = SortOrder.NEWEST,
)
