package io.github.poo0123.speedhistory

import java.math.BigInteger
import java.net.InetAddress
import java.util.Locale

/**
 * 外部IPアドレスからキャリアを判定する。
 * Ookla Speedtest の CSV にはキャリア名の列がないため、取り込み時にこれで補う。
 *
 * 1. IP → 回線事業者（会社）: 下の表（JPNIC/APNIC の登録情報で確認済みの範囲）で判定。
 *    表にないものは NetLookup が公開の登録情報(RDAP)に問い合わせる。
 * 2. 回線事業者 ＋ 回線の種類 → 表示するキャリア名（carrierFor）
 */
object CarrierGuess {
    const val DOCOMO = "docomo"
    const val KDDI = "au(KDDI)"
    const val RAKUTEN = "楽天モバイル"
    const val SOFTBANK = "SoftBank"
    const val WIFI = "Wi-Fi"
    const val UNKNOWN = "不明"

    val MAJOR = listOf(DOCOMO, KDDI, RAKUTEN, SOFTBANK)

    /** 親会社の回線を使うサブブランド（キャリア変更の選択肢に使う） */
    val BRANDS: Map<String, List<String>> = linkedMapOf(
        KDDI to listOf("povo", "UQ mobile"),
        DOCOMO to listOf("ahamo", "irumo", "eximo"),
        SOFTBANK to listOf("LINEMO", "Y!mobile"),
        RAKUTEN to emptyList(),
    )

    private class Range(val start: BigInteger, val end: BigInteger, val org: String)

    private fun r(start: String, end: String, org: String) =
        Range(num(InetAddress.getByName(start)), num(InetAddress.getByName(end)), org)

    private val ranges = listOf(
        // NTT docomo
        r("49.96.0.0", "49.111.255.255", "NTT DOCOMO"),
        r("1.72.0.0", "1.79.255.255", "NTT DOCOMO"),
        r("1.66.0.0", "1.67.255.255", "NTT DOCOMO"),
        r("27.230.0.0", "27.230.127.255", "NTT DOCOMO"),
        r("160.249.0.0", "160.249.255.255", "NTT DOCOMO"),
        r("240a::", "240a:7f:ffff:ffff:ffff:ffff:ffff:ffff", "NTT DOCOMO"),
        // KDDI（au / povo / UQ）
        r("2001:268::", "2001:268:ffff:ffff:ffff:ffff:ffff:ffff", "KDDI"),
        r("106.128.0.0", "106.191.255.255", "KDDI"),
        r("59.132.0.0", "59.132.255.255", "KDDI"),
        r("182.248.0.0", "182.249.255.255", "KDDI"),
        r("111.86.0.0", "111.86.255.255", "KDDI"),
        r("27.80.0.0", "27.80.255.255", "KDDI"),
        // 楽天モバイル
        r("133.106.8.0", "133.106.255.255", "Rakuten Mobile"),
        r("240b:c000::", "240b:c0ff:ffff:ffff:ffff:ffff:ffff:ffff", "Rakuten Mobile"),
        // SoftBank（Y!mobile / LINEMO 含む。固定回線と共用の範囲もあり、回線の種類で区別する）
        r("126.0.0.0", "126.255.255.255", "SoftBank"),
        r("60.96.0.0", "60.127.255.255", "SoftBank"),
        r("2400:2000::", "2400:2fff:ffff:ffff:ffff:ffff:ffff:ffff", "SoftBank"),
        // 固定回線・格安SIMの事業者
        r("2400:4000::", "2400:43ff:ffff:ffff:ffff:ffff:ffff:ffff", "OCN"),
        r("114.177.0.0", "114.177.127.255", "OCN"),
        r("153.161.0.0", "153.161.127.255", "OCN"),
        r("153.240.0.0", "153.240.127.255", "OCN"),
        r("180.0.0.0", "180.0.127.255", "OCN"),
        r("2001:240::", "2001:240:ff:ffff:ffff:ffff:ffff:ffff", "IIJ"),
        r("160.86.0.0", "160.86.31.255", "So-net"),
        r("2404:7a80::", "2404:7a87:ffff:ffff:ffff:ffff:ffff:ffff", "BIGLOBE"),
        r("2405:6580::", "2405:6587:ffff:ffff:ffff:ffff:ffff:ffff", "ASAHIネット"),
        r("2405:1202::", "2405:1203:ffff:ffff:ffff:ffff:ffff:ffff", "J:COM"),
        r("210.194.0.0", "210.194.255.255", "J:COM"),
        r("240b::", "240b:3f:ffff:ffff:ffff:ffff:ffff:ffff", "JPNE(v6プラス)"),
        r("240b:240::", "240b:27f:ffff:ffff:ffff:ffff:ffff:ffff", "JPNE(v6プラス)"),
    )

    private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private val IPV6 = Regex("^[0-9a-fA-F:]+$")

    /** 数字のIPリテラルだけを扱う（ホスト名でDNS問い合わせが走らないように） */
    private fun parse(ip: String): InetAddress? {
        val s = ip.trim()
        if (!(IPV4.matches(s) || (s.contains(':') && IPV6.matches(s)))) return null
        return runCatching { InetAddress.getByName(s) }.getOrNull()
    }

    /** IP → 回線事業者（表にない場合は null） */
    fun orgFor(ip: String): String? {
        val a = parse(ip) ?: return null
        val n = num(a)
        val v6 = a.address.size == 16
        return ranges.firstOrNull { (it.end.bitLength() > 32) == v6 && n >= it.start && n <= it.end }?.org
    }

    /**
     * ネットワークの先頭部分（IPv4 は /24、IPv6 は /48）。
     * 端末ごとの部分は捨てるので、個人を特定しにくく、同じ回線の結果をまとめるのに使える。
     */
    fun prefixOf(ip: String): String {
        val a = parse(ip) ?: return ""
        val b = a.address.copyOf()
        return if (b.size == 4) {
            "${b[0].toInt() and 255}.${b[1].toInt() and 255}.${b[2].toInt() and 255}.0/24"
        } else {
            val g = (0 until 3).map { ((b[it * 2].toInt() and 255) shl 8) or (b[it * 2 + 1].toInt() and 255) }
            g.joinToString(":") { Integer.toHexString(it) } + "::/48"
        }
    }

    /**
     * ネットワークの先頭部分（prefixOf の値）→ アドレス帯（IPv6 は /36、IPv4 は /16）。
     * KDDI などは SIM（APN）ごとに別のアドレス帯を割り当てるので、au と povo のような
     * 同じ会社の別の SIM をこの単位で見分ける。
     */
    fun poolOf(prefix: String): String {
        val a = parse(prefix.substringBefore('/')) ?: return ""
        val b = a.address
        return if (b.size == 4) {
            "${b[0].toInt() and 255}.${b[1].toInt() and 255}.0.0/16"
        } else {
            val first = ((b[0].toInt() and 255) shl 8) or (b[1].toInt() and 255)
            val second = ((b[2].toInt() and 255) shl 8) or (b[3].toInt() and 255)
            val third = (b[4].toInt() and 0xF0) shl 8
            "${Integer.toHexString(first)}:${Integer.toHexString(second)}:${Integer.toHexString(third)}::/36"
        }
    }

    /** SIM のオペレーター名（端末の SIM 情報）→ アプリで使うキャリア名。空なら null */
    fun simLabel(simOperatorName: String): String? {
        val name = simOperatorName.trim()
        val n = name.lowercase(Locale.ROOT)
        return when {
            name.isEmpty() -> null
            "povo" in n -> "povo"
            "uq" in n -> "UQ mobile"
            "ahamo" in n -> "ahamo"
            "irumo" in n -> "irumo"
            "eximo" in n -> "eximo"
            "linemo" in n -> "LINEMO"
            "y!mobile" in n || "ymobile" in n -> "Y!mobile"
            "docomo" in n -> DOCOMO
            n == "au" || "kddi" in n -> KDDI
            "rakuten" in n || "楽天" in name -> RAKUTEN
            "softbank" in n -> SOFTBANK
            else -> name
        }
    }

    fun isMobile(connType: String) = connType != WIFI && connType != "有線"

    /** 回線事業者名（表の名前や登録情報の組織名）→ キャリア名。大手でなければ null */
    fun majorFromOrg(org: String): String? {
        val o = org.lowercase(Locale.ROOT)
        return when {
            "docomo business" in o -> null // NTT ドコモビジネス（OCN）は固定回線・格安SIM側
            "docomo" in o -> DOCOMO
            "kddi" in o || "okinawa cellular" in o -> KDDI
            "rakuten" in o -> RAKUTEN
            "softbank" in o || "bbtec" in o || "wireless city planning" in o -> SOFTBANK
            else -> null
        }
    }

    /**
     * 表示するキャリア名を決める。
     * Wi-Fi・有線は「Wi-Fi」、モバイル回線は大手4社か「○○（格安SIM等）」、分からなければ「不明」。
     */
    fun carrierFor(connType: String, org: String?): String = when {
        !isMobile(connType) -> WIFI
        org.isNullOrBlank() -> UNKNOWN
        // 回線の種類が分からない行：大手4社ならそのキャリア、それ以外の事業者は固定回線（Wi-Fi）とみなす
        connType == UNKNOWN -> majorFromOrg(org) ?: WIFI
        else -> majorFromOrg(org) ?: shortOrg(org) // 格安SIM・海外の回線などは事業者名をそのまま出す
    }

    /** 登録機関そのもの（未割り当て・予約済みのアドレス）は事業者が分からない扱いにする */
    fun isRegistry(org: String): Boolean {
        val o = org.lowercase(Locale.ROOT)
        return listOf("network information cent", "apnic", "ripe ncc", "arin", "lacnic", "afrinic", "iana", "jpnic", "reserved")
            .any { it in o }
    }

    /** 登録上の名前 → 一般的な呼び名（表で判定したときと同じ表記にそろえる） */
    private val ALIASES = listOf(
        "open computer network" to "OCN", "docomo business" to "OCN", "ocn" to "OCN",
        "iij" to "IIJ", "internet initiative japan" to "IIJ",
        "so-net" to "So-net", "biglobe" to "BIGLOBE", "asahi net" to "ASAHIネット",
        "jcom" to "J:COM", "j:com" to "J:COM", "jupiter telecommunication" to "J:COM",
        "japan internet xing" to "JPNE(v6プラス)", "optage" to "オプテージ(mineo等)",
    )

    /** 登録情報の長い組織名を短くする */
    fun shortOrg(org: String): String {
        val o = org.lowercase(Locale.ROOT)
        ALIASES.firstOrNull { it.first in o }?.let { return it.second }
        return trimOrg(org)
    }

    private fun trimOrg(org: String): String = org
        .replace(Regex("(?i)\\b(co\\.?,?\\s*ltd\\.?|inc\\.?|corporation|corp\\.?|ltd\\.?|k\\.k\\.)"), "")
        .replace(Regex("[,.\\s]+$"), "")
        .trim()
        .take(28)

    private fun num(a: InetAddress) = BigInteger(1, a.address)
}
