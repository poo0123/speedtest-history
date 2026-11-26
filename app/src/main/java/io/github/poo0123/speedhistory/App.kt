package io.github.poo0123.speedhistory

import android.app.Application
import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

/** 起動時に、設定で選んだテーマ（システムに合わせる / ライト / ダーク）を当てる */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        AppCompatDelegate.setDefaultNightMode(themeMode(this))
    }

    companion object {
        private const val PREF_THEME = "theme"

        fun themeMode(context: Context): Int =
            context.getSharedPreferences("ui", Context.MODE_PRIVATE)
                .getInt(PREF_THEME, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)

        fun setThemeMode(context: Context, mode: Int) {
            context.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putInt(PREF_THEME, mode).apply()
            AppCompatDelegate.setDefaultNightMode(mode)
        }
    }
}

