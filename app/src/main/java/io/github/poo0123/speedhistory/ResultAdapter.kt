package io.github.poo0123.speedhistory

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import io.github.poo0123.speedhistory.databinding.ItemResultBinding
import java.text.SimpleDateFormat
import java.util.Locale

class ResultAdapter(private val onClick: (SpeedResult) -> Unit) :
    ListAdapter<SpeedResult, ResultAdapter.VH>(DIFF) {

    class VH(val b: ItemResultBinding) : RecyclerView.ViewHolder(b.root)

    private val dateFmt = SimpleDateFormat("yyyy/MM/dd(E) HH:mm", Locale.JAPAN)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemResultBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val r = getItem(position)
        with(holder.b) {
            dateText.text = dateFmt.format(r.timestamp)
            connText.text = r.connType
            carrierText.text = r.carrier
            speedText.text = "↓ ${SpeedStyle.fmt(r.downloadMbps)}  ↑ ${SpeedStyle.fmt(r.uploadMbps)} Mbps   Ping ${SpeedStyle.fmt(r.pingMs)} ms"
            speedBar.setBackgroundColor(SpeedStyle.color(Metric.DOWNLOAD, r.downloadMbps))
            val place = when {
                r.address.isNotBlank() -> "📍 ${r.address}"
                r.hasLocation -> "📍 %.5f, %.5f".format(Locale.US, r.lat, r.lon)
                else -> "位置情報なし"
            }
            placeText.text = if (r.memo.isNotBlank()) "$place　📝 ${r.memo}" else place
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
