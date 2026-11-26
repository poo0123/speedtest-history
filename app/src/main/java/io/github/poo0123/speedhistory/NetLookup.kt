package io.github.poo0123.speedhistory

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * キャリアが分からないモバイル回線のネットワークを、公開の登録情報（APNIC の RDAP、無料・キー不要）で調べる。
 * 送るのはネットワークの先頭部分（IPv4 は /24、IPv6 は /48）だけ。メニューからオフにできる。
 */
object NetLookup {
    const val PREF_KEY = "net_lookup"

    fun enabled(context: Context) =
        context.getSharedPreferences("ui", Context.MODE_PRIVATE).getBoolean(PREF_KEY, true)

    /** RDAP で組織名を調べる（例 "Japan Nation-wide Network of Softbank Corp."）。失敗したら null */
    fun orgOf(prefix: String): String? {
        val addr = prefix.substringBefore('/')
        if (addr.isBlank()) return null
        return runCatching {
            val c = (URL("https://rdap.apnic.net/ip/$addr").openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
                instanceFollowRedirects = true // APNIC 以外の地域は他の RIR へ転送される
                setRequestProperty("Accept", "application/rdap+json")
                setRequestProperty("User-Agent", "SpeedtestHistory/1.0 (Android)")
            }
            try {
                if (c.responseCode !in 200..299) return null
                organization(JSONObject(c.inputStream.bufferedReader().use { it.readText() }))
            } finally {
                c.disconnect()
            }
        }.onFailure { Log.w(MainActivity.TAG, "rdap failed $prefix: ${it.message}") }.getOrNull()
    }

    /** RDAP の応答から組織名を取り出す（説明文 → 登録者名 → ネットワーク名の順） */
    fun organization(json: JSONObject): String? {
        json.optJSONArray("remarks")?.let { rs ->
            for (i in 0 until rs.length()) {
                val d = rs.optJSONObject(i)?.optJSONArray("description") ?: continue
                for (j in 0 until d.length()) d.optString(j).takeIf { it.isNotBlank() }?.let { return it.trim() }
            }
        }
        json.optJSONArray("entities")?.let { es ->
            for (i in 0 until es.length()) {
                val v = es.optJSONObject(i)?.optJSONArray("vcardArray")?.optJSONArray(1) ?: continue
                for (j in 0 until v.length()) {
                    val f = v.optJSONArray(j) ?: continue
                    if (f.optString(0) == "fn") f.optString(3).takeIf { it.isNotBlank() }?.let { return it.trim() }
                }
            }
        }
        return json.optString("name").takeIf { it.isNotBlank() }
    }
}

/** 「不明」のキャリアを記憶している対応表と登録情報の調査で埋め、SIM のアドレス帯で SIM ごとに分ける */
object CarrierResolver {
    /** 戻り値：キャリアが更新された結果の件数 */
    suspend fun resolve(context: Context): Int = withContext(Dispatchers.IO) {
        ResultDb(context).use { db ->
            runCatching { db.learnDevicePools(SimDetector.current(context)) }
                .onFailure { Log.w(MainActivity.TAG, "sim detect failed", it) }
            var updated = db.applyNetMaps()
            if (NetLookup.enabled(context)) {
                val known = db.netMaps().map { it.prefix }.toSet()
                val todo = db.unknownPrefixes().filter { it !in known }.take(50) // 1回に調べるのは最大50ネットワーク
                for (p in todo) {
                    val org = NetLookup.orgOf(p)
                    // 分からなかった・登録機関しか返らなかったネットワークも記録して、何度も問い合わせないようにする
                    val carrier = when {
                        org == null -> continue
                        CarrierGuess.isRegistry(org) -> CarrierGuess.UNKNOWN
                        else -> CarrierGuess.majorFromOrg(org) ?: CarrierGuess.shortOrg(org)
                    }
                    db.saveNetMap(ResultDb.NetMap(p, if (carrier == CarrierGuess.UNKNOWN) "" else CarrierGuess.shortOrg(org), carrier, "rdap"))
                    Log.i(MainActivity.TAG, "rdap $p -> '$org' => $carrier")
                }
                if (todo.isNotEmpty()) updated += db.applyNetMaps()
            }
            // 最後に SIM のアドレス帯（au と povo など）で分ける
            db.applySimPools()
            updated
        }
    }
}
