package io.github.poo0123.speedhistory

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** CSV（このアプリの書き出し / Ookla Speedtest の results.csv）を DB に取り込む */
object Importer {
    suspend fun import(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
        runCatching {
            val text = context.contentResolver.openInputStream(uri)!!.use { it.readBytes().toString(Charsets.UTF_8) }
            importText(context, text)
        }.getOrElse { Log.e(MainActivity.TAG, "import failed", it); "取り込みに失敗しました: ${it.message}" }
    }

    suspend fun importText(context: Context, text: String): String = withContext(Dispatchers.IO) {
        Log.d(MainActivity.TAG, "import header: ${text.lineSequence().firstOrNull()?.take(300)}")
        val parsed = CsvIO.parse(text)
        if (parsed.rows.isEmpty()) return@withContext "取り込める行がありませんでした（CSVの形式を確認してください）"
        val added = ResultDb(context).use { it.insertAll(parsed.rows) }
        // 表で分からなかったキャリアを、記憶している設定と登録情報の調査で埋める
        val resolved = runCatching { CarrierResolver.resolve(context) }.getOrDefault(0)
        val byCarrier = parsed.rows.groupingBy { it.carrier }.eachCount()
        Log.i(MainActivity.TAG, "import: parsed=${parsed.rows.size} added=$added skipped=${parsed.skipped} resolved=$resolved carriers=$byCarrier")
        "${added}件を取り込みました" +
            (if (parsed.rows.size > added) "（重複 ${parsed.rows.size - added}件は除外）" else "") +
            (if (parsed.skipped > 0) "（読めない行 ${parsed.skipped}件）" else "")
    }
}
