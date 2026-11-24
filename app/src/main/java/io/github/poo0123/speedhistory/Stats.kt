package io.github.poo0123.speedhistory

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/** 統計タブ用の集計 */
object Stats {
    data class Group(
        val label: String,
        val count: Int,
        val medDown: Double,
        val avgDown: Double,
        val medUp: Double,
        val medPing: Double,
    )

    private fun of(label: String, list: List<SpeedResult>) = Group(
        label = label,
        count = list.size,
        medDown = median(list.map { it.downloadMbps }),
        avgDown = list.map { it.downloadMbps }.average(),
        medUp = median(list.map { it.uploadMbps }),
        medPing = median(list.map { it.pingMs }),
    )

    fun overall(list: List<SpeedResult>) = of("全体", list)

    fun byCarrier(list: List<SpeedResult>) =
        list.groupBy { it.carrier }.map { (k, v) -> of(k, v) }.sortedByDescending { it.count }

    fun byConn(list: List<SpeedResult>) =
        list.groupBy { it.connType }.map { (k, v) -> of(k, v) }.sortedByDescending { it.count }

    /** 3時間ごとの時間帯 */
    fun byHour(list: List<SpeedResult>): List<Group> {
        val cal = Calendar.getInstance()
        return list.groupBy {
            cal.timeInMillis = it.timestamp
            cal.get(Calendar.HOUR_OF_DAY) / 3
        }.toSortedMap().map { (k, v) -> of("%d〜%d時".format(k * 3, k * 3 + 3), v) }
    }

    /** 月ごとの推移（新しい月が上） */
    fun byMonth(list: List<SpeedResult>): List<Group> {
        val f = SimpleDateFormat("yyyy/MM", Locale.US)
        return list.groupBy { f.format(it.timestamp) }.toSortedMap(compareByDescending { it }).map { (k, v) -> of(k, v) }
    }

    /** 住所の「都道府県＋市区町村」単位（測定回数の多い順） */
    fun byArea(list: List<SpeedResult>, limit: Int = 20): List<Group> =
        list.mapNotNull { r -> area(r.address)?.let { it to r } }
            .groupBy({ it.first }, { it.second })
            .map { (k, v) -> of(k, v) }
            .sortedWith(compareByDescending<Group> { it.count }.thenByDescending { it.medDown })
            .take(limit)

    private val AREA = Regex("^(.{2,3}?[都道府県])(.+?郡.+?[町村]|.+?市.+?区|.+?[市区町村])")

    fun area(address: String): String? {
        if (address.isBlank()) return null
        val m = AREA.find(address) ?: return null
        return m.groupValues[1] + m.groupValues[2]
    }
}

fun median(values: List<Double>): Double {
    if (values.isEmpty()) return Double.NaN
    val s = values.sorted()
    val m = s.size / 2
    return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2
}
