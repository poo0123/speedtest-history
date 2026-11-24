package io.github.poo0123.speedhistory

import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.poo0123.speedhistory.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.graphics.Typeface
import android.view.Gravity
import androidx.core.content.edit
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.overlay.FolderOverlay
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.infowindow.InfoWindow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Speedtest 履歴ビューア。
 * Ookla Speedtest アプリの「結果 → 共有」で書き出した results.csv を取り込み（ImportActivity）、
 * キャリア・回線・期間・キーワードで検索し、一覧と地図で速度を表示する。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var db: ResultDb
    private lateinit var geo: LocationHelper
    private val adapter = ResultAdapter { showDetail(it) }

    private var filter = HistoryFilter()
    private var metric = Metric.DOWNLOAD
    private var results: List<SpeedResult> = emptyList()

    private var refreshJob: Job? = null
    private var searchJob: Job? = null
    private var addressJob: Job? = null
    private val addressTried = HashSet<Long>()
    private var rebuildingChips = false

    private var needFit = true
    private var focusId: Long? = null
    private val markerFolder = FolderOverlay()

    /** Fold を開いたときなど横幅 600dp 以上：一覧と地図を横に並べる */
    private var isWide = false
    /** 1画面で地図タブを見ていた状態から2画面になったか（1画面に戻ったら地図タブへ戻す） */
    private var wasOnMap = false
    private val prefs by lazy { getSharedPreferences("ui", MODE_PRIVATE) }

    private val dateFmt = SimpleDateFormat("yyyy/MM/dd(E) HH:mm", Locale.JAPAN)

    private val exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        uri ?: return@registerForActivityResult
        val list = results
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri)!!.use { it.write(CsvIO.export(list).toByteArray(Charsets.UTF_8)) }
                }.isSuccess
            }
            toast(if (ok) "${list.size}件を書き出しました" else "書き出しに失敗しました")
        }
    }

    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { importUri(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Configuration.getInstance().apply {
            userAgentValue = "$packageName/1.0"
            osmdroidBasePath = File(cacheDir, "osmdroid")
            osmdroidTileCache = File(cacheDir, "osmdroid/tiles")
        }
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            val s = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(s.left, s.top, s.right, 0)
            insets
        }

        db = ResultDb(this)
        geo = LocationHelper(this)

        b.toolbar.inflateMenu(R.menu.main_menu)
        b.toolbar.setOnMenuItemClickListener {
            when (it.itemId) {
                R.id.action_filter -> {
                    b.chipRows.isVisible = !b.chipRows.isVisible
                    prefs.edit { putBoolean("chips", b.chipRows.isVisible) }
                }
                R.id.action_howto -> showHowTo()
                R.id.action_import -> importLauncher.launch(arrayOf("text/*", "application/csv", "application/vnd.ms-excel", "application/octet-stream"))
                R.id.action_export -> exportLauncher.launch("speedtest_history_${SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())}.csv")
                R.id.action_reset_filter -> resetFilter()
                R.id.action_delete_all -> confirmDeleteAll()
            }
            true
        }

        setupFilterUi()
        setupMap()

        b.historyList.layoutManager = LinearLayoutManager(this)
        b.historyList.adapter = adapter

        b.chipRows.isVisible = prefs.getBoolean("chips", true)
        b.bottomNav.setOnItemSelectedListener { showTab(it.itemId); true }
        applyLayoutMode()

        refresh()
        handleIncoming(intent)
    }

    /** Fold の開閉や回転（Activity は作り直さず、検索条件を保ったまま配置だけ変える） */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLayoutMode()
    }

    private fun applyLayoutMode() {
        val wide = resources.configuration.screenWidthDp >= 600
        val changed = wide != isWide
        isWide = wide
        b.bottomNav.menu.findItem(R.id.nav_map).isVisible = !wide
        b.bottomNav.menu.findItem(R.id.nav_history).title = if (wide) "履歴・地図" else "履歴"
        var tab = b.bottomNav.selectedItemId
        if (wide && tab == R.id.nav_map) { tab = R.id.nav_history; wasOnMap = true }
        if (!wide && changed && wasOnMap && tab == R.id.nav_history) tab = R.id.nav_map
        if (!wide || tab == R.id.nav_stats) wasOnMap = false
        if (b.bottomNav.selectedItemId != tab) b.bottomNav.selectedItemId = tab else showTab(tab)
        if (changed) needFit = true
        Log.i(TAG, "layout mode wide=$wide width=${resources.configuration.screenWidthDp}dp")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncoming(intent)
    }

    override fun onResume() {
        super.onResume()
        b.map.onResume()
    }

    override fun onPause() {
        b.map.onPause()
        super.onPause()
    }

    // ---------------------------------------------------------------- 取り込み

    private fun importUri(uri: Uri) {
        lifecycleScope.launch { onImported(Importer.import(this@MainActivity, uri)) }
    }

    private fun onImported(msg: String) {
        toast(msg)
        needFit = true
        refresh()
        b.bottomNav.selectedItemId = R.id.nav_history
    }

    /** ImportActivity（共有からの取り込み）の結果を受け取る */
    private fun handleIncoming(intent: Intent?) {
        val msg = intent?.getStringExtra(EXTRA_IMPORT_MESSAGE) ?: return
        intent.removeExtra(EXTRA_IMPORT_MESSAGE) // 回転などで二重表示しない
        onImported(msg)
    }

    private fun showHowTo() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Ookla Speedtest から取り込む")
            .setMessage(
                "1. Speedtest（Ookla）アプリを開く\n" +
                    "2. 右上のメニュー →「結果」\n" +
                    "3. 右上の共有ボタン（□↑）をタップ\n" +
                    "4. 共有先で「Speedtest履歴」を選ぶ\n\n" +
                    "すでに取り込んだ結果は自動的に除外されるので、何度取り込んでも重複しません。\n" +
                    "キャリアは測定時のIPアドレスから判定します（docomo / au(KDDI) / 楽天モバイル / SoftBank）。"
            )
            .setPositiveButton("OK", null)
            .show()
    }

    // ---------------------------------------------------------------- タブ

    private fun showTab(id: Int) {
        val stats = id == R.id.nav_stats
        b.pageStats.isVisible = stats
        b.contentRow.isVisible = !stats
        placeFilterPanel(inPane = isWide && !stats)
        if (isWide) {
            b.pageHistory.isVisible = true
            b.pageMap.isVisible = true
            b.paneDivider.isVisible = true
        } else {
            b.pageHistory.isVisible = id == R.id.nav_history
            b.pageMap.isVisible = id == R.id.nav_map
            b.paneDivider.isVisible = false
        }
        b.toolbar.title = when {
            stats -> "統計"
            id == R.id.nav_map -> "地図で見る"
            else -> "Speedtest履歴"
        }
        hideKeyboard()
        if (stats) renderStats()
        if (b.pageMap.isVisible && !stats) b.map.post { applyMapFocusOrFit() }
    }

    private fun mapVisible() = b.pageMap.isVisible && b.contentRow.isVisible

    /**
     * 2画面表示では絞り込みパネルを一覧ペインの上に置き、地図に縦いっぱいを使わせる
     * （横向きのスマホでも地図が潰れないように）。それ以外は画面上部に戻す。
     */
    private fun placeFilterPanel(inPane: Boolean) {
        val panel = b.filterPanel
        val target: android.view.ViewGroup = if (inPane) b.historyHeader else b.root
        if (panel.parent === target) return
        (panel.parent as? android.view.ViewGroup)?.removeView(panel)
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        if (inPane) b.historyHeader.addView(panel, android.widget.FrameLayout.LayoutParams(lp))
        else b.root.addView(panel, 1, lp) // ツールバーの直下
    }


    // ---------------------------------------------------------------- 検索条件

    private fun setupFilterUi() {
        b.searchEdit.doAfterTextChanged { text ->
            searchJob?.cancel()
            searchJob = lifecycleScope.launch {
                delay(300)
                val kw = text?.toString().orEmpty()
                if (kw != filter.keyword) updateFilter(filter.copy(keyword = kw))
            }
        }
        b.searchEdit.setOnEditorActionListener { _, _, _ -> hideKeyboard(); true }

        Period.entries.forEach { p ->
            val chip = newChip(b.periodChips, p.label).apply { tag = p; isChecked = p == filter.period }
            b.periodChips.addView(chip)
        }
        b.periodChips.setOnCheckedStateChangeListener { group, ids ->
            val p = ids.firstOrNull()?.let { group.findViewById<Chip>(it).tag as Period } ?: Period.ALL
            if (p != filter.period) updateFilter(filter.copy(period = p))
        }

        b.sortChip.setOnClickListener { v ->
            PopupMenu(this, v).apply {
                SortOrder.entries.forEachIndexed { i, s -> menu.add(0, i, i, s.label) }
                setOnMenuItemClickListener { item ->
                    updateFilter(filter.copy(sort = SortOrder.entries[item.itemId])); true
                }
            }.show()
        }

        val mins = listOf<Double?>(null, 10.0, 30.0, 100.0, 300.0, 1000.0)
        b.minSpeedChip.setOnClickListener { v ->
            PopupMenu(this, v).apply {
                mins.forEachIndexed { i, mbps -> menu.add(0, i, i, mbps?.let { "下り ${it.toInt()} Mbps 以上" } ?: "下限なし") }
                setOnMenuItemClickListener { item ->
                    updateFilter(filter.copy(minDownloadMbps = mins[item.itemId])); true
                }
            }.show()
        }
    }

    private fun newChip(group: ChipGroup, text: String): Chip =
        (layoutInflater.inflate(R.layout.chip_filter, group, false) as Chip).apply {
            id = View.generateViewId()
            this.text = text
        }

    private fun updateFilter(f: HistoryFilter) {
        filter = f
        needFit = true
        refresh()
    }

    private fun resetFilter() {
        filter = HistoryFilter()
        b.searchEdit.setText("")
        (0 until b.periodChips.childCount).map { b.periodChips.getChildAt(it) }
            .firstOrNull { it.tag == Period.ALL }?.let { (it as Chip).isChecked = true }
        needFit = true
        refresh()
    }

    /** キャリア・回線のチップを件数つきで作り直す（選択状態は保持） */
    private fun rebuildDynamicChips(carriers: List<Pair<String, Int>>, conns: List<Pair<String, Int>>) {
        rebuildingChips = true
        fillChips(b.carrierChips, carriers, { filter.carriers }) { filter = filter.copy(carriers = it) }
        fillChips(b.connChips, conns, { filter.connTypes }) { filter = filter.copy(connTypes = it) }
        rebuildingChips = false
        b.sortChip.text = filter.sort.label
        b.minSpeedChip.text = filter.minDownloadMbps?.let { "下り${it.toInt()}Mbps以上" } ?: "下り下限なし"
    }

    private fun fillChips(
        group: ChipGroup,
        items: List<Pair<String, Int>>,
        current: () -> Set<String>,
        apply: (Set<String>) -> Unit,
    ) {
        val selected = current()
        group.removeAllViews()
        val all = newChip(group, "すべて").apply { isChecked = selected.isEmpty() }
        all.setOnCheckedChangeListener { _, checked ->
            if (rebuildingChips) return@setOnCheckedChangeListener
            if (checked) { apply(emptySet()); needFit = true; refresh() } else if (current().isEmpty()) all.isChecked = true
        }
        group.addView(all)
        for ((name, count) in items) {
            val chip = newChip(group, "$name ($count)").apply { tag = name; isChecked = name in selected }
            chip.setOnCheckedChangeListener { _, checked ->
                if (rebuildingChips) return@setOnCheckedChangeListener
                apply(if (checked) current() + name else current() - name)
                needFit = true
                refresh()
            }
            group.addView(chip)
        }
    }

    // ---------------------------------------------------------------- 一覧更新

    private fun refresh() {
        refreshJob?.cancel()
        val f = filter
        refreshJob = lifecycleScope.launch {
            val data = withContext(Dispatchers.IO) {
                Snapshot(db.query(f), db.carrierCounts(), db.connTypeCounts(), db.count())
            }
            results = data.list
            rebuildDynamicChips(data.carriers, data.conns)
            adapter.submitList(data.list)
            b.emptyText.isVisible = data.list.isEmpty()
            b.emptyText.text = if (data.total == 0) EMPTY_GUIDE else "条件に合う履歴がありません"
            b.summaryText.text = summary(data.list, data.total)
            Log.d(TAG, "query $f -> ${data.list.size}/${data.total} rows, carriers=${data.carriers}")
            updateMarkers()
            if (b.pageStats.isVisible) renderStats()
            fillAddresses()
        }
    }

    private data class Snapshot(
        val list: List<SpeedResult>,
        val carriers: List<Pair<String, Int>>,
        val conns: List<Pair<String, Int>>,
        val total: Int,
    )

    private fun summary(list: List<SpeedResult>, total: Int): String {
        if (list.isEmpty()) return "0件 / 全${total}件"
        val d = list.map { it.downloadMbps }
        return "${list.size}件 / 全${total}件　平均 ↓${SpeedStyle.fmt(d.average())} ↑${SpeedStyle.fmt(list.map { it.uploadMbps }.average())} Mbps・" +
            "Ping ${SpeedStyle.fmt(list.map { it.pingMs }.average())} ms　最速 ↓${SpeedStyle.fmt(d.max())}"
    }

    /**
     * Ookla の CSV には住所がないので、座標から住所を順次補完する（地名で検索できるように）。
     * 近い地点（約100m）は同じ住所を使い回して問い合わせ回数を抑える。
     */
    private fun fillAddresses() {
        if (addressJob?.isActive == true || !geo.available()) return
        addressJob = lifecycleScope.launch {
            val cache = HashMap<String, String>()
            var updated = 0
            while (true) {
                val batch = withContext(Dispatchers.IO) { db.missingAddress(200) }.filter { it.id !in addressTried }
                if (batch.isEmpty()) break
                for (r in batch) {
                    addressTried += r.id
                    val key = "%.3f,%.3f".format(Locale.US, r.lat, r.lon)
                    val addr = cache[key] ?: geo.address(r.lat!!, r.lon!!).also { cache[key] = it }
                    if (addr.isNotBlank()) {
                        withContext(Dispatchers.IO) { db.updateAddress(r.id, addr) }
                        updated++
                    }
                }
                Log.i(TAG, "address backfill: updated=$updated lookups=${cache.size}")
                refreshQuiet()
            }
        }
    }

    /** 住所補完後の再表示（地図の表示範囲は動かさない） */
    private suspend fun refreshQuiet() {
        val f = filter
        val list = withContext(Dispatchers.IO) { db.query(f) }
        results = list
        adapter.submitList(list)
    }

    // ---------------------------------------------------------------- 詳細

    private fun showDetail(r: SpeedResult) {
        val msg = buildString {
            appendLine("下り：${SpeedStyle.fmt(r.downloadMbps)} Mbps")
            appendLine("上り：${SpeedStyle.fmt(r.uploadMbps)} Mbps")
            appendLine("Ping：${SpeedStyle.fmt(r.pingMs)} ms")
            appendLine()
            appendLine("キャリア：${r.carrier}")
            appendLine("回線：${r.connType}")
            if (r.isp.isNotBlank()) appendLine("回線事業者：${r.isp}")
            if (r.server.isNotBlank()) appendLine("サーバー：${r.server}")
            appendLine()
            if (r.address.isNotBlank()) appendLine("場所：${r.address}")
            if (r.hasLocation) appendLine("座標：%.6f, %.6f".format(Locale.US, r.lat, r.lon)) else appendLine("位置情報なし")
            if (r.memo.isNotBlank()) appendLine("メモ：${r.memo}")
            if (r.sourceId.isNotBlank()) appendLine("結果ID：${r.sourceId}")
        }
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(dateFmt.format(r.timestamp))
            .setMessage(msg.trimEnd())
            .setNeutralButton("メモ編集") { _, _ -> editMemo(r) }
            .setNegativeButton("削除") { _, _ -> confirmDelete(r) }
        if (r.hasLocation) dlg.setPositiveButton("地図で表示") { _, _ ->
            focusId = r.id
            if (isWide && b.contentRow.isVisible) applyMapFocusOrFit()
            else b.bottomNav.selectedItemId = if (isWide) R.id.nav_history else R.id.nav_map
        } else dlg.setPositiveButton("閉じる", null)
        dlg.show()
    }

    private fun editMemo(r: SpeedResult) {
        val edit = EditText(this).apply { setText(r.memo); setSingleLine() }
        val box = FrameLayout(this).apply {
            val p = (20 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0); addView(edit)
        }
        MaterialAlertDialogBuilder(this).setTitle("メモ（検索に使えます）").setView(box)
            .setPositiveButton("保存") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { db.updateMemo(r.id, edit.text.toString().trim()) }
                    refresh()
                }
            }
            .setNegativeButton("キャンセル", null).show()
    }

    private fun confirmDelete(r: SpeedResult) {
        MaterialAlertDialogBuilder(this).setTitle("この結果を削除しますか？")
            .setMessage("${dateFmt.format(r.timestamp)}　↓${SpeedStyle.fmt(r.downloadMbps)} Mbps（${r.carrier}）")
            .setPositiveButton("削除") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { db.delete(r.id) }
                    refresh()
                }
            }
            .setNegativeButton("キャンセル", null).show()
    }

    private fun confirmDeleteAll() {
        MaterialAlertDialogBuilder(this).setTitle("すべての履歴を削除しますか？")
            .setMessage("このアプリに取り込んだ履歴がすべて消えます（Ookla アプリ側のデータは消えません）。元に戻せません。")
            .setPositiveButton("すべて削除") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { db.deleteAll() }
                    addressTried.clear()
                    resetFilter()
                }
            }
            .setNegativeButton("キャンセル", null).show()
    }

    // ---------------------------------------------------------------- 地図

    private fun setupMap() {
        val map = b.map
        map.setTileSource(TileSourceFactory.MAPNIK) // OpenStreetMap 標準地図
        map.setMultiTouchControls(true)
        map.zoomController.setVisibility(CustomZoomButtonsController.Visibility.SHOW_AND_FADEOUT)
        map.isTilesScaledToDpi = true
        map.minZoomLevel = 4.0
        map.controller.setZoom(5.5)
        map.controller.setCenter(GeoPoint(36.2, 138.25)) // 日本全体
        map.overlays.add(MapEventsOverlay(object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(p: GeoPoint?): Boolean {
                InfoWindow.closeAllInfoWindowsOn(map); return true
            }
            override fun longPressHelper(p: GeoPoint?) = false
        }))
        map.overlays.add(markerFolder)

        b.metricToggle.check(R.id.metricDown)
        b.metricToggle.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            metric = when (id) { R.id.metricUp -> Metric.UPLOAD; R.id.metricPing -> Metric.PING; else -> Metric.DOWNLOAD }
            updateMarkers()
        }
        b.fitButton.setOnClickListener { fitToMarkers(force = true) }
        updateLegend(emptyList())
    }

    /** 地図に複数キャリアが出ているとき（キャリア「すべて」など）はキャリア別ラベルを付ける */
    private fun showCarrierTags(located: List<SpeedResult>) = located.map { it.carrier }.distinct().size > 1

    /** 凡例：速度の色分け＋（キャリア「すべて」のとき）キャリアのラベル */
    private fun updateLegend(carriers: List<String>) {
        val legend = b.legend
        legend.removeAllViews()
        val d = resources.displayMetrics.density
        fun swatchRow(label: String, color: Int, badge: String? = null) = TextView(this).apply {
            text = label
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
            compoundDrawablePadding = (6 * d).toInt()
            val sw = if (badge == null) {
                GradientDrawable().apply { setColor(color); cornerRadius = 3 * d; setSize((12 * d).toInt(), (12 * d).toInt()) }
            } else {
                SpeedStyle.carrierBadge(this@MainActivity, badge, color)
            }
            setCompoundDrawablesRelativeWithIntrinsicBounds(sw, null, null, null)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        legend.addView(text("${metric.label}（${metric.unit}）", com.google.android.material.R.style.TextAppearance_Material3_LabelMedium))
        for (band in SpeedStyle.bands(metric)) legend.addView(swatchRow(band.label, band.color))
        if (carriers.isNotEmpty()) {
            legend.addView(text("キャリア", com.google.android.material.R.style.TextAppearance_Material3_LabelMedium).apply {
                setPadding(0, (6 * d).toInt(), 0, 0)
            })
            for (c in carriers) {
                val tag = SpeedStyle.carrierTag(c)
                legend.addView(swatchRow(c, tag.color, tag.label))
            }
        }
    }

    /** 1件ずつ吹き出しマーカーを置く（キャリア「すべて」のときは左端にキャリアのラベル） */
    private fun updateMarkers() {
        val map = b.map
        InfoWindow.closeAllInfoWindowsOn(map)
        markerFolder.items.clear()
        val located = results.filter { it.hasLocation }.sortedBy { it.timestamp } // 新しい結果を上に描く
        val tags = showCarrierTags(located)
        for (r in located) markerFolder.add(singleMarker(r, tags))
        val carriers = if (tags) located.groupingBy { it.carrier }.eachCount().entries.sortedByDescending { it.value }.map { it.key } else emptyList()
        updateLegend(carriers)
        val noLoc = results.size - located.size
        b.mapInfo.text = "地図上 ${located.size}件" + if (noLoc > 0) "（位置なし ${noLoc}件）" else ""
        map.invalidate()
        if (mapVisible()) map.post { applyMapFocusOrFit() }
    }

    private fun singleMarker(r: SpeedResult, withCarrier: Boolean) = Marker(b.map).apply {
        position = GeoPoint(r.lat!!, r.lon!!)
        icon = SpeedStyle.markerIcon(this@MainActivity, metric, metric.valueOf(r), if (withCarrier) r.carrier else null)
        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
        title = "${dateFmt.format(r.timestamp)}　${r.carrier}（${r.connType}）"
        snippet = "↓ ${SpeedStyle.fmt(r.downloadMbps)} Mbps　↑ ${SpeedStyle.fmt(r.uploadMbps)} Mbps　Ping ${SpeedStyle.fmt(r.pingMs)} ms"
        subDescription = listOf(r.address, r.memo).filter { it.isNotBlank() }.joinToString("　")
        relatedObject = r
        setOnMarkerClickListener { m, mv ->
            InfoWindow.closeAllInfoWindowsOn(mv)
            m.showInfoWindow()
            mv.controller.animateTo(m.position)
            true
        }
    }

    private fun applyMapFocusOrFit() {
        val id = focusId
        if (id != null) {
            val marker = markerFolder.items.filterIsInstance<Marker>().firstOrNull { (it.relatedObject as? SpeedResult)?.id == id }
            if (marker != null) {
                focusId = null
                needFit = false
                b.map.controller.setZoom(17.0)
                b.map.controller.setCenter(marker.position)
                marker.showInfoWindow()
                return
            }
        }
        if (needFit) fitToMarkers(force = false)
    }

    private fun fitToMarkers(force: Boolean) {
        val map = b.map
        val pts = markerFolder.items.filterIsInstance<Marker>().map { it.position }
        if (pts.isEmpty()) {
            if (force) toast("地図に表示できる履歴がありません")
            return
        }
        val d = resources.displayMetrics.density
        val minSide = minOf(map.width, map.height)
        // 地図が極端に小さい（未レイアウト・横向きで潰れている）ときは合わせない。
        // 余白が地図より大きいと osmdroid のズーム計算が止まらなくなるため。
        if (minSide < 120 * d) return
        needFit = false
        val box = BoundingBox.fromGeoPointsSafe(pts)
        if (pts.size == 1 || (box.latitudeSpan < 0.002 && box.longitudeSpanWithDateLine < 0.002)) {
            map.controller.setZoom(16.0)
            map.controller.setCenter(pts.last())
        } else {
            map.zoomToBoundingBox(box, false, minOf((48 * d).toInt(), minSide / 6))
        }
    }

    // ---------------------------------------------------------------- 統計

    /** 現在の検索条件に合う結果を、キャリア・回線・時間帯・エリア・月ごとに比較する */
    private fun renderStats() {
        val box = b.statsContainer
        box.removeAllViews()
        val list = results
        if (list.isEmpty()) {
            box.addView(text("条件に合う履歴がありません", com.google.android.material.R.style.TextAppearance_Material3_BodyMedium))
            return
        }
        val all = Stats.overall(list)
        box.addView(text("${list.size}件（検索条件に連動）", com.google.android.material.R.style.TextAppearance_Material3_LabelLarge))
        box.addView(text(
            "下り 中央値 ${SpeedStyle.fmt(all.medDown)} / 平均 ${SpeedStyle.fmt(all.avgDown)} Mbps\n" +
                "上り 中央値 ${SpeedStyle.fmt(all.medUp)} Mbps　Ping 中央値 ${SpeedStyle.fmt(all.medPing)} ms",
            com.google.android.material.R.style.TextAppearance_Material3_BodyMedium
        ))
        section("キャリア別（タップで絞り込み）", Stats.byCarrier(list)) { g ->
            updateFilter(filter.copy(carriers = setOf(g.label)))
            b.bottomNav.selectedItemId = R.id.nav_history
        }
        section("回線別（タップで絞り込み）", Stats.byConn(list)) { g ->
            updateFilter(filter.copy(connTypes = setOf(g.label)))
            b.bottomNav.selectedItemId = R.id.nav_history
        }
        section("時間帯別", Stats.byHour(list), null)
        val areas = Stats.byArea(list)
        if (areas.isNotEmpty()) section("よく測る場所 上位${areas.size}（タップで地図表示）", areas) { g ->
            b.searchEdit.setText(g.label)
            b.bottomNav.selectedItemId = if (isWide) R.id.nav_history else R.id.nav_map
        }
        section("月ごとの推移", Stats.byMonth(list), null)
    }

    private fun section(title: String, groups: List<Stats.Group>, onClick: ((Stats.Group) -> Unit)?) {
        val d = resources.displayMetrics.density
        b.statsContainer.addView(text(title, com.google.android.material.R.style.TextAppearance_Material3_TitleSmall).apply {
            setPadding(0, (20 * d).toInt(), 0, (6 * d).toInt())
        })
        val max = groups.maxOfOrNull { it.medDown }?.takeIf { it > 0 } ?: 1.0
        for (g in groups) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, (6 * d).toInt(), 0, (6 * d).toInt())
                if (onClick != null) {
                    isClickable = true
                    val tv = android.util.TypedValue()
                    theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                    setBackgroundResource(tv.resourceId)
                    setOnClickListener { onClick(g) }
                }
            }
            row.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(text(g.label, com.google.android.material.R.style.TextAppearance_Material3_LabelLarge).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(text("${g.count}件", com.google.android.material.R.style.TextAppearance_Material3_BodySmall))
            })
            // 下り中央値の棒グラフ
            row.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val frac = (g.medDown / max).coerceIn(0.02, 1.0).toFloat()
                addView(View(context).apply {
                    background = GradientDrawable().apply { setColor(SpeedStyle.color(Metric.DOWNLOAD, g.medDown)); cornerRadius = 4 * d }
                    layoutParams = LinearLayout.LayoutParams(0, (10 * d).toInt(), frac * 0.7f)
                })
                addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(0, 1, (1 - frac) * 0.7f) })
                addView(text("↓${SpeedStyle.fmt(g.medDown)}", com.google.android.material.R.style.TextAppearance_Material3_LabelMedium).apply {
                    setTypeface(typeface, Typeface.BOLD)
                    gravity = Gravity.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.3f)
                })
            })
            row.addView(text(
                "中央値 ↓${SpeedStyle.fmt(g.medDown)} ↑${SpeedStyle.fmt(g.medUp)} Mbps・Ping ${SpeedStyle.fmt(g.medPing)} ms（平均↓${SpeedStyle.fmt(g.avgDown)}）",
                com.google.android.material.R.style.TextAppearance_Material3_BodySmall
            ))
            b.statsContainer.addView(row)
        }
    }

    private fun text(s: String, style: Int) = TextView(this).apply {
        text = s
        setTextAppearance(style)
    }

    // ---------------------------------------------------------------- util

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(b.root.windowToken, 0)
        b.searchEdit.clearFocus()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    companion object {
        const val TAG = "SpeedHistory"
        const val EXTRA_IMPORT_MESSAGE = "import_message"
        private const val EMPTY_GUIDE =
            "まだ履歴がありません。\n\n" +
                "Speedtest（Ookla）アプリで\n" +
                "メニュー →「結果」→ 右上の共有ボタン\n" +
                "→「Speedtest履歴」を選ぶと取り込めます。"
    }
}
