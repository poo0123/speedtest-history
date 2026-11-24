package io.github.poo0123.speedhistory

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/**
 * 他アプリ（Ookla Speedtest など）の「共有」からファイルを受け取る入口。
 * 取り込みが終わったら本体画面を自分のタスクで開き、共有元アプリの中には残らない。
 */
class ImportActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_SEND -> if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
        android.util.Log.i(MainActivity.TAG, "incoming ${intent.action} type=${intent.type} uri=$uri")
        lifecycleScope.launch {
            val msg = when {
                uri != null -> Importer.import(this@ImportActivity, uri)
                !text.isNullOrBlank() -> Importer.importText(this@ImportActivity, text)
                else -> "共有された内容を読み取れませんでした"
            }
            startActivity(
                Intent(this@ImportActivity, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra(MainActivity.EXTRA_IMPORT_MESSAGE, msg)
            )
            finish()
        }
    }
}
