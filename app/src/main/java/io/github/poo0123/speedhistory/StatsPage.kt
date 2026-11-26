package io.github.poo0123.speedhistory

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.R as MR
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors

/**
 * 統計タブ：現在の検索条件に合う結果を、キャリア・回線・時間帯・場所・月ごとに中央値で比べる。
 * 行をタップしたときの動き（絞り込み・地図表示）は MainActivity から渡す。
 */
class StatsPage(
    private val context: Context,
    private val box: LinearLayout,
    private val onCarrier: (String) -> Unit,
    private val onConn: (String) -> Unit,
    private val onArea: (String) -> Unit,
) {
    var metric = Metric.DOWNLOAD
    /** 比較表を並べる列数（広い画面では 2） */
    var columns = 1
    private var list: List<SpeedResult> = emptyList()
    private var columnViews: List<LinearLayout> = emptyList()
    private val d = context.resources.displayMetrics.density

    fun render(results: List<SpeedResult>) {
        list = results
        box.removeAllViews()
        if (list.isEmpty()) {
            box.addView(text("条件に合う履歴がありません", MR.style.TextAppearance_Material3_BodyLarge).apply {
                gravity = Gravity.CENTER
                setTextColor(muted())
                setPadding(0, (48 * d).toInt(), 0, 0)
            })
            return
        }

        // 比べる指標の切り替え
        box.addView(ChipGroup(context).apply {
            isSingleSelection = true
            isSelectionRequired = true
            setPadding(0, (4 * d).toInt(), 0, 0)
            Metric.entries.forEach { m ->
                val chip = LayoutInflater.from(context).inflate(R.layout.chip_filter, this, false) as Chip
                chip.id = View.generateViewId()
                chip.text = "${m.label}で比べる"
                chip.isChecked = m == metric
                chip.setOnCheckedChangeListener { _, checked -> if (checked && metric != m) { metric = m; render(list) } }
                addView(chip)
            }
        })

        // 全体のまとめ（大きな数字）
        val all = Stats.overall(list)
        box.addView(card {
            addView(text("${list.size}件の中央値", MR.style.TextAppearance_Material3_LabelLarge).apply { setTextColor(muted()) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, (8 * d).toInt(), 0, 0)
                addView(bigNumber("下り", all.medDown, "Mbps", Metric.DOWNLOAD))
                addView(bigNumber("上り", all.medUp, "Mbps", Metric.UPLOAD))
                addView(bigNumber("Ping", all.medPing, "ms", Metric.PING))
            })
        })

        // 比較表は列に順番に振り分ける（広い画面では 2 列）
        columnViews = List(columns) { i ->
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { if (i > 0) marginStart = (12 * d).toInt() }
            }
        }
        box.addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            columnViews.forEach { addView(it) }
        })

        section("キャリア・SIM別", "タップでそのキャリアに絞り込み", Stats.byCarrier(list)) { onCarrier(it.label) }
        section("回線別", "タップでその回線に絞り込み", Stats.byConn(list)) { onConn(it.label) }
        section("時間帯別", null, Stats.byHour(list), null)
        val areas = Stats.byArea(list, 10)
        if (areas.isNotEmpty()) section("よく測る場所（上位${areas.size}）", "タップでその場所を地図で表示", areas) { onArea(it.label) }
        val months = Stats.byMonth(list)
        section("月ごとの推移" + if (months.size > 12) "（直近12か月）" else "", null, months.take(12), null)
    }

    private fun Stats.Group.value(m: Metric) = when (m) {
        Metric.DOWNLOAD -> medDown
        Metric.UPLOAD -> medUp
        Metric.PING -> medPing
    }

    /** 1つの比較表：名前と件数 ｜ 棒グラフ ｜ 中央値。一番良い値に★ */
    private fun section(title: String, hint: String?, groups: List<Stats.Group>, onClick: ((Stats.Group) -> Unit)?) {
        if (groups.isEmpty()) return
        val m = metric
        val values = groups.map { it.value(m) }.filter { !it.isNaN() }
        val max = values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        val best = if (groups.size > 1) (if (m == Metric.PING) values.minOrNull() else values.maxOrNull()) else null
        columnViews.minBy { it.childCount }.addView(card {
            addView(text(title, MR.style.TextAppearance_Material3_TitleMedium))
            addView(text(
                listOfNotNull("${m.label}の中央値（${m.unit}）", hint).joinToString("・"),
                MR.style.TextAppearance_Material3_BodySmall
            ).apply { setTextColor(muted()); setPadding(0, 0, 0, (6 * d).toInt()) })
            for (g in groups) addView(groupRow(g, g.value(m), max, best, m, onClick))
        })
    }

    private fun groupRow(g: Stats.Group, v: Double, max: Double, best: Double?, m: Metric, onClick: ((Stats.Group) -> Unit)?) =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (48 * d).toInt()
            setPadding(0, (4 * d).toInt(), 0, (4 * d).toInt())
            if (onClick != null) {
                val tv = TypedValue()
                context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                setBackgroundResource(tv.resourceId)
                setOnClickListener { onClick(g) }
            }
            // 名前と件数
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.36f)
                addView(text(g.label, MR.style.TextAppearance_Material3_LabelLarge).apply {
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                })
                addView(text("${g.count}件", MR.style.TextAppearance_Material3_BodySmall).apply { setTextColor(muted()) })
            })
            // 棒グラフ（薄い下地の上に色付きの棒）
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, (12 * d).toInt(), 0.44f).apply { marginEnd = (8 * d).toInt() }
                background = GradientDrawable().apply { setColor(track()); cornerRadius = 6 * d }
                val frac = if (v.isNaN()) 0f else (v / max).coerceIn(0.03, 1.0).toFloat()
                addView(View(context).apply {
                    background = GradientDrawable().apply { setColor(SpeedStyle.color(m, v)); cornerRadius = 6 * d }
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, frac)
                })
                addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1 - frac) })
            })
            // 中央値（一番良いものに★）
            addView(text((if (best != null && v == best) "★" else "") + SpeedStyle.fmt(v), MR.style.TextAppearance_Material3_TitleMedium).apply {
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.2f)
            })
        }

    private fun card(build: LinearLayout.() -> Unit): View =
        MaterialCardView(context, null, MR.attr.materialCardViewFilledStyle).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = (12 * d).toInt() }
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                val p = (16 * d).toInt()
                setPadding(p, p, p, p)
                build()
            })
        }

    /** 見出し・大きな数字（速さで色分け）・単位の縦並び。詳細シートでも使う */
    fun bigNumber(label: String, value: Double, unit: String, m: Metric) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        addView(text(label, MR.style.TextAppearance_Material3_LabelMedium).apply { setTextColor(muted()); gravity = Gravity.CENTER })
        addView(text(SpeedStyle.fmt(value), MR.style.TextAppearance_Material3_HeadlineMedium).apply {
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(SpeedStyle.color(m, value))
            gravity = Gravity.CENTER
        })
        addView(text(unit, MR.style.TextAppearance_Material3_BodySmall).apply { setTextColor(muted()); gravity = Gravity.CENTER })
    }

    private fun muted() = MaterialColors.getColor(box, MR.attr.colorOnSurfaceVariant)
    private fun track() = MaterialColors.getColor(box, MR.attr.colorSurfaceContainerHighest)

    private fun text(s: String, style: Int) = TextView(context).apply {
        text = s
        setTextAppearance(style)
    }
}
