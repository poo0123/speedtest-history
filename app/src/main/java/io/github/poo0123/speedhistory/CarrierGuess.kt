package io.github.poo0123.speedhistory

import java.math.BigInteger
import java.net.InetAddress

/**
 * 外部IPアドレスからキャリア/ISPを推定する（オフライン・JPNIC/APNIC登録情報で確認済みの範囲のみ）。
 * Ookla Speedtest の CSV にはキャリア名の列がないため、取り込み時にこれで補う。
 */
object CarrierGuess {
    const val DOCOMO = "docomo"
    const val KDDI = "au(KDDI)"
    const val RAKUTEN = "楽天モバイル"
    const val SOFTBANK = "SoftBank"
    const val WIFI = "Wi-Fi"

    data class Guess(val carrier: String, val org: String, val mobile: Boolean)

    private class Range(val start: BigInteger, val end: BigInteger, val guess: Guess)

    private fun r(start: String, end: String, carrier: String, org: String, mobile: Boolean) =
        Range(num(InetAddress.getByName(start)), num(InetAddress.getByName(end)), Guess(carrier, org, mobile))

    private val ranges = listOf(
        // NTT docomo（モバイル）
        r("49.96.0.0", "49.111.255.255", DOCOMO, "NTT DOCOMO", true),
        r("1.72.0.0", "1.79.255.255", DOCOMO, "NTT DOCOMO", true),
        r("1.66.0.0", "1.67.255.255", DOCOMO, "NTT DOCOMO", true),
        r("27.230.0.0", "27.230.127.255", DOCOMO, "NTT DOCOMO", true),
        r("240a::", "240a:7f:ffff:ffff:ffff:ffff:ffff:ffff", DOCOMO, "NTT DOCOMO", true),
        // KDDI（au / povo / UQ）
        r("2001:268::", "2001:268:ffff:ffff:ffff:ffff:ffff:ffff", KDDI, "KDDI", true),
        r("106.128.0.0", "106.191.255.255", KDDI, "KDDI", true),
        r("59.132.0.0", "59.132.255.255", KDDI, "KDDI", true),
        r("182.248.0.0", "182.248.255.255", KDDI, "KDDI", true),
        r("111.86.0.0", "111.86.255.255", KDDI, "KDDI", true),
        // 楽天モバイル
        r("133.106.8.0", "133.106.255.255", RAKUTEN, "Rakuten Mobile", true),
        r("240b:c000::", "240b:c0ff:ffff:ffff:ffff:ffff:ffff:ffff", RAKUTEN, "Rakuten Mobile", true),
        // SoftBank
        r("126.0.0.0", "126.31.255.255", SOFTBANK, "SoftBank", true),
        r("2400:2000::", "2400:2fff:ffff:ffff:ffff:ffff:ffff:ffff", SOFTBANK, "SoftBank", true),
        // 固定回線（Wi-Fi 時の ISP 名）
        r("2400:4000::", "2400:43ff:ffff:ffff:ffff:ffff:ffff:ffff", WIFI, "OCN", false),
        r("114.177.0.0", "114.177.127.255", WIFI, "OCN", false),
        r("153.161.0.0", "153.161.127.255", WIFI, "OCN", false),
        r("2405:1202::", "2405:1203:ffff:ffff:ffff:ffff:ffff:ffff", WIFI, "J:COM", false),
        r("210.194.0.0", "210.194.255.255", WIFI, "J:COM", false),
        r("240b::", "240b:3f:ffff:ffff:ffff:ffff:ffff:ffff", WIFI, "JPNE(v6プラス)", false),
    )

    private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private val IPV6 = Regex("^[0-9a-fA-F:]+$")

    fun lookup(ip: String): Guess? {
        val s = ip.trim()
        // 数字のIPリテラルだけを扱う（ホスト名でDNS問い合わせが走らないように）
        if (!(IPV4.matches(s) || (s.contains(':') && IPV6.matches(s)))) return null
        val n = runCatching { num(InetAddress.getByName(s)) }.getOrNull() ?: return null
        val isV6 = s.contains(':')
        return ranges.firstOrNull { sameFamily(it, isV6) && n >= it.start && n <= it.end }?.guess
    }

    private fun sameFamily(r: Range, v6: Boolean) = (r.end.bitLength() > 32) == v6

    private fun num(a: InetAddress) = BigInteger(1, a.address)
}
