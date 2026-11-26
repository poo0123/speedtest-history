package io.github.poo0123.speedhistory

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import io.github.poo0123.speedhistory.databinding.ItemResultBinding
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

class ResultAdapter(private val onClick: (SpeedResult) -> Unit) :
    ListAdapter<SpeedResult, ResultAdapter.VH>(DIFF) {

    class VH(val b: ItemResultBinding) : RecyclerView.ViewHolder(b.root)

    // 一覧は幅が狭いので、今年の結果は年を省く
    private val thisYearFmt = SimpleDateFormat("M/d(E) HH:mm", Locale.JAPAN)
    private val otherYearFmt = SimpleDateFormat("yyyy/M/d HH:mm", Locale.JAPAN)
    private val thisYearStart = Calendar.getInstance().apply {
        set(get(Calendar.YEAR), Calendar.JANUARY, 1, 0, 0, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemResultBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val r = getItem(position)
        with(holder.b) {
            val context = root.context
            val d = context.resources.displayMetrics.density
            val color = SpeedStyle.color(Metric.DOWNLOAD, r.downloadMbps)
            val onColor = SpeedStyle.textOn(color)
            speedTile.background = GradientDrawable().apply { setColor(color); cornerRadius = 10 * d }
            downText.text = SpeedStyle.fmt(r.downloadMbps)
            downText.setTextColor(onColor)
            downUnit.setTextColor(onColor)

            val tag = SpeedStyle.carrierTag(r.carrier)
            carrierText.text = r.carrier
            carrierText.setCompoundDrawablesRelativeWithIntrinsicBounds(SpeedStyle.carrierBadge(context, tag.label, tag.color), null, null, null)
            connText.text = r.connType
            dateText.text = (if (r.timestamp >= thisYearStart) thisYearFmt else otherYearFmt).format(r.timestamp)
            val place = when {
                r.address.isNotBlank() -> r.address
                r.hasLocation -> "%.5f, %.5f".format(Locale.US, r.lat, r.lon)
                else -> "位置情報なし"
            }
            // 1行に上り・Ping・場所・メモをまとめて、カードを低く保つ
            detailText.text = listOfNotNull(
                "↑${SpeedStyle.fmt(r.uploadMbps)}・Ping ${SpeedStyle.fmt(r.pingMs)}ms",
                place,
                r.memo.takeIf { it.isNotBlank() }?.let { "📝 $it" },
            ).joinToString("　")
            root.setOnClickListener { onClick(r) }
        }
    }

    companion object {
        val DIFF = object : DiffUtil.ItemCallback<SpeedResult>() {
            override fun areItemsTheSame(a: SpeedResult, b: SpeedResult) = a.id == b.id
            override fun areContentsTheSame(a: SpeedResult, b: SpeedResult) = a == b
        }
    }
}
