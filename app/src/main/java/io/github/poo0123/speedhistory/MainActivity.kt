package io.github.poo0123.speedhistory

import android.content.Intent
import android.content.res.Configuration as AndroidConfiguration
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.google.android.material.R as MR
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.poo0123.speedhistory.databinding.ActivityMainBinding
import io.github.poo0123.speedhistory.databinding.SheetDetailBinding
import io.github.poo0123.speedhistory.databinding.SheetFilterBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
 * キャリア（SIM）・回線・期間・キーワードで検索し、一覧・地図・統計で速度を表示する。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var db: ResultDb
    private lateinit var geo: LocationHelper
    private lateinit var statsPage: StatsPage
    private val adapter = ResultAdapter { showDetail(it) }

    private var filter = HistoryFilter()
    private var metric = Metric.DOWNLOAD
    private var results: List<SpeedResult> = emptyList()
    private var connCounts: List<Pair<String, Int>> = emptyList()

    private var refreshJob: Job? = null
    private var searchJob: Job? = null
    private var addressJob: Job? = null
    private val addressTried = HashSet<Long>()
    private var rebuildingChips = false
    private var lastShownFilter: HistoryFilter? = null

    private var needFit = true
    private var focusId: Long? = null
    private val markerFolder = FolderOverlay()

    /** 地図を全画面で表示中（検索欄・下のタブ・システムバーを隠す） */
    private var mapFullscreen = false
    /** Fold を開いたときなど横幅 600dp 以上：左端の縦メニュー＋履歴・統計を複数列で表示 */
    private var isWide = false
    private val exitFullscreenOnBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = setMapFullscreen(false)
    }
    private val prefs by lazy { getSharedPreferences("ui", MODE_PRIVATE) }

    private val dateFmt = SimpleDateFormat("yyyy/MM/dd(E) HH:mm", Locale.JAPAN)
    private val dayFmt = SimpleDateFormat("yyyy/MM/dd", Locale.JAPAN)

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
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            // 下のタブがないとき（広い画面）は、画面下端のナビゲーションバーの分を空ける
            v.setPadding(bars.left, bars.top, bars.right, if (b.bottomNav.isVisible) 0 else bars.bottom)
            // 全画面の地図ではシステムバーが消えるので、カメラの穴の分だけ地図の操作部品を内側に寄せる
            b.mapOverlay.setPadding(
                maxOf(0, cutout.left - bars.left), maxOf(0, cutout.top - bars.top), maxOf(0, cutout.right - bars.right), 0
            )
            insets
        }

        db = ResultDb(this)
        geo = LocationHelper(this)
        statsPage = StatsPage(
            this, b.statsContainer,
            onCarrier = { carrier ->
                updateFilter(filter.copy(carriers = setOf(carrier)))
                b.bottomNav.selectedItemId = R.id.nav_history
            },
            onConn = { conn ->
                updateFilter(filter.copy(connTypes = setOf(conn)))
                b.bottomNav.selectedItemId = R.id.nav_history
            },
            onArea = { area -> showAreaOnMap(area) },
        )

        setupFilterUi()
        setupMap()
        setupSettings()

        b.historyList.layoutManager = GridLayoutManager(this, 1)
        b.historyList.adapter = adapter
        b.bottomNav.setOnItemSelectedListener { showTab(it.itemId); true }
        b.navRail.setOnItemSelectedListener {
            if (b.bottomNav.selectedItemId != it.itemId) b.bottomNav.selectedItemId = it.itemId
            true
        }
        onBackPressedDispatcher.addCallback(this, exitFullscreenOnBack)

        if (savedInstanceState != null) restoreState(savedInstanceState)
        applyScreenWidth()
        if (savedInstanceState?.getBoolean(S_FULLSCREEN) == true) setMapFullscreen(true)

        refresh()
        // テーマ変更などで作り直したときに、取り込み結果のお知らせを二重に出さない
        if (savedInstanceState == null) handleIncoming(intent)
        resolveCarriers(showToast = false)
    }

    /** 「不明」のキャリアを埋め、この端末の SIM のアドレス帯を覚えて SIM ごとに分ける（バックグラウンド） */
    private fun resolveCarriers(showToast: Boolean) {
        lifecycleScope.launch {
            val n = runCatching { CarrierResolver.resolve(this@MainActivity) }.getOrDefault(0)
            Log.i(TAG, "carrier resolve updated=$n")
            refresh()
            if (b.pageSettings.root.isVisible) renderSettings()
            if (showToast) toast(if (n > 0) "${n}件のキャリアを判定しました" else "SIM とキャリアの判別を更新しました")
        }
    }

    /** Fold の開閉や回転（Activity は作り直さず、配置だけ変える） */
    override fun onConfigurationChanged(newConfig: AndroidConfiguration) {
        super.onConfigurationChanged(newConfig)
        applyScreenWidth()
    }

    /** 画面の横幅に合わせて、タブの位置・履歴と統計の列数・設定の幅を変える */
    private fun applyScreenWidth() {
        val widthDp = resources.configuration.screenWidthDp
        val d = resources.displayMetrics.density
        isWide = widthDp >= 600
        (b.historyList.layoutManager as GridLayoutManager).spanCount = when {
            widthDp >= 900 -> 3
            isWide -> 2
            else -> 1
        }
        statsPage.columns = if (isWide) 2 else 1
        // 設定は横に伸びすぎないよう、広い画面では中央の 720dp に収める
        val side = (maxOf(16, (widthDp - 720) / 2) * d).toInt()
        val settingsBody = b.pageSettings.root.getChildAt(0)
        settingsBody.setPadding(side, settingsBody.paddingTop, side, settingsBody.paddingBottom)
        Log.i(TAG, "screen width=${widthDp}dp wide=$isWide")
        showTab(b.bottomNav.selectedItemId)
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

    // ---------------------------------------------------------------- 状態の保存（テーマ変更・端末の外観変更で作り直すとき）

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(S_KEYWORD, filter.keyword)
        outState.putStringArrayList(S_CARRIERS, ArrayList(filter.carriers))
        outState.putStringArrayList(S_CONNS, ArrayList(filter.connTypes))
        outState.putString(S_PERIOD, filter.period.name)
        outState.putDouble(S_MIN_DOWN, filter.minDownloadMbps ?: -1.0)
        outState.putString(S_SORT, filter.sort.name)
        outState.putInt(S_TAB, b.bottomNav.selectedItemId)
        outState.putString(S_METRIC, metric.name)
        outState.putString(S_STATS_METRIC, statsPage.metric.name)
        outState.putBoolean(S_FULLSCREEN, mapFullscreen)
        // 一度も表示していない地図は位置が決まっていないので保存しない（作り直した後に結果へ合わせる）
        if (b.map.width > 0 && !needFit) {
            outState.putDouble(S_MAP_LAT, b.map.mapCenter.latitude)
            outState.putDouble(S_MAP_LON, b.map.mapCenter.longitude)
            outState.putDouble(S_MAP_ZOOM, b.map.zoomLevelDouble)
        }
    }

    private fun restoreState(s: Bundle) {
        filter = HistoryFilter(
            keyword = s.getString(S_KEYWORD).orEmpty(),
            carriers = s.getStringArrayList(S_CARRIERS).orEmpty().toSet(),
            connTypes = s.getStringArrayList(S_CONNS).orEmpty().toSet(),
            period = Period.valueOf(s.getString(S_PERIOD) ?: Period.ALL.name),
            minDownloadMbps = s.getDouble(S_MIN_DOWN, -1.0).takeIf { it >= 0 },
            sort = SortOrder.valueOf(s.getString(S_SORT) ?: SortOrder.NEWEST.name),
        )
        metric = Metric.valueOf(s.getString(S_METRIC) ?: Metric.DOWNLOAD.name)
        b.metricToggle.check(metricButton(metric))
        statsPage.metric = Metric.valueOf(s.getString(S_STATS_METRIC) ?: Metric.DOWNLOAD.name)
        b.bottomNav.selectedItemId = s.getInt(S_TAB, R.id.nav_history)
        if (s.containsKey(S_MAP_ZOOM)) {
            b.map.controller.setZoom(s.getDouble(S_MAP_ZOOM))
            b.map.controller.setCenter(GeoPoint(s.getDouble(S_MAP_LAT), s.getDouble(S_MAP_LON)))
            needFit = false
        }
    }

    // ---------------------------------------------------------------- 取り込み

    private fun importUri(uri: Uri) {
        lifecycleScope.launch { onImported(Importer.import(this@MainActivity, uri)) }
    }

    private fun onImported(msg: String) {
        toast(msg)
        needFit = true
        lastShownFilter = null // 新しく入った結果が見えるよう、一覧を先頭に戻す
        if (mapFullscreen) setMapFullscreen(false)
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
            .setTitle("Speedtest（Ookla）から取り込む")
            .setMessage(
                "1. Speedtest（Ookla）アプリを開く\n" +
                    "2. 右上のメニュー →「結果」\n" +
                    "3. 右上の共有ボタンをタップ\n" +
                    "4. 共有先で「Speedtest履歴」を選ぶ\n\n" +
                    "すでに取り込んだ結果は自動的に除外されるので、何度取り込んでも重複しません。\n\n" +
                    "キャリアは測定時の IP アドレスから判定し、この端末の SIM（povo・au など）のアドレス帯は自動で覚えて SIM ごとに分けます。"
            )
            .setPositiveButton("OK", null)
            .show()
    }

    // ---------------------------------------------------------------- タブ・全画面

    private fun showTab(id: Int) {
        val stats = id == R.id.nav_stats
        val settings = id == R.id.nav_settings
        val content = !stats && !settings
        // 全画面は地図が見えているタブでだけ続ける
        if (mapFullscreen && id != R.id.nav_map) {
            setMapFullscreen(false)
            return
        }
        val full = mapFullscreen
        b.pageStats.isVisible = stats
        b.pageSettings.root.isVisible = settings
        b.contentRow.isVisible = content
        b.filterPanel.isVisible = !settings && !full
        b.toolbar.isVisible = settings
        b.toolbar.title = "設定"
        b.bottomNav.isVisible = !full && !isWide
        b.navRail.isVisible = !full && isWide
        b.navRail.menu.findItem(id)?.isChecked = true
        ViewCompat.requestApplyInsets(b.root)
        b.pageHistory.isVisible = id == R.id.nav_history
        b.pageMap.isVisible = id == R.id.nav_map
        hideKeyboard()
        if (stats) statsPage.render(results)
        if (settings) renderSettings()
        // 読み込み中なら、読み込み後に updateMarkers が位置を合わせる
        if (mapVisible() && refreshJob?.isActive != true) b.map.post { applyMapFocusOrFit() }
    }

    private fun mapVisible() = b.pageMap.isVisible && b.contentRow.isVisible

    private fun setMapFullscreen(on: Boolean) {
        mapFullscreen = on
        exitFullscreenOnBack.isEnabled = on
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        b.fullscreenButton.setImageResource(if (on) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen)
        b.fullscreenButton.contentDescription = if (on) "全画面表示を終了" else "地図を全画面で表示"
        showTab(b.bottomNav.selectedItemId)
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
        b.filterButton.setOnClickListener { showFilterSheet() }
    }

    /** 回線・期間・下りの速さ・並べ替えを下から出るシートで選ぶ（選ぶとすぐ反映） */
    private fun showFilterSheet() {
        val sheet = BottomSheetDialog(this)
        val s = SheetFilterBinding.inflate(layoutInflater)
        sheet.setContentView(s.root)
        for ((name, count) in connCounts) {
            s.connChips.addView(newChip(s.connChips, "$name ($count)").apply {
                isChecked = name in filter.connTypes
                setOnCheckedChangeListener { _, checked ->
                    updateFilter(filter.copy(connTypes = if (checked) filter.connTypes + name else filter.connTypes - name))
                }
            })
        }
        singleChoice(s.periodChips, Period.entries.map { it.label to it }, filter.period) {
            updateFilter(filter.copy(period = it))
        }
        singleChoice(s.minSpeedChips, MIN_SPEEDS.map { (it?.let { mbps -> "${mbps.toInt()} Mbps以上" } ?: "指定なし") to it }, filter.minDownloadMbps) {
            updateFilter(filter.copy(minDownloadMbps = it))
        }
        singleChoice(s.sortChips, SortOrder.entries.map { it.label to it }, filter.sort) {
            updateFilter(filter.copy(sort = it))
        }
        s.resetButton.setOnClickListener { resetFilter(); sheet.dismiss() }
        s.doneButton.setOnClickListener { sheet.dismiss() }
        sheet.show()
    }

    private fun <T> singleChoice(group: ChipGroup, options: List<Pair<String, T>>, selected: T, onPick: (T) -> Unit) {
        for ((label, value) in options) {
            group.addView(newChip(group, label).apply {
                isChecked = value == selected
                setOnCheckedChangeListener { _, checked -> if (checked) onPick(value) }
            })
        }
    }

    private fun newChip(group: ChipGroup, text: String): Chip =
        (layoutInflater.inflate(R.layout.chip_filter, group, false) as Chip).apply {
            id = View.generateViewId()
            this.text = text
        }

    /** 絞り込みを変えても地図の位置・拡大率はそのまま */
    private fun updateFilter(f: HistoryFilter) {
        filter = f
        refresh()
    }

    private fun resetFilter() {
        searchJob?.cancel()
        filter = HistoryFilter()
        b.searchEdit.setText("")
        refresh()
    }

    /** キャリア（SIM）のチップを件数つきで作り直す（選択状態は保持） */
    private fun rebuildCarrierChips(carriers: List<Pair<String, Int>>) {
        rebuildingChips = true
        val group = b.carrierChips
        val selected = filter.carriers
        val d = resources.displayMetrics.density
        group.removeAllViews()
        val all = newChip(group, "すべて").apply { isChecked = selected.isEmpty() }
        all.setOnCheckedChangeListener { _, checked ->
            if (rebuildingChips) return@setOnCheckedChangeListener
            if (checked) updateFilter(filter.copy(carriers = emptySet())) else if (filter.carriers.isEmpty()) all.isChecked = true
        }
        group.addView(all)
        for ((name, count) in carriers) {
            val chip = newChip(group, "$name $count").apply {
                tag = name
                isChecked = name in selected
                // 地図のマーカー・一覧のラベルと同じ色の丸
                chipIcon = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(SpeedStyle.carrierTag(name).color) }
                chipIconSize = 10 * d
                isChipIconVisible = true
            }
            chip.setOnCheckedChangeListener { _, checked ->
                if (rebuildingChips) return@setOnCheckedChangeListener
                updateFilter(filter.copy(carriers = if (checked) filter.carriers + name else filter.carriers - name))
            }
            group.addView(chip)
        }
        rebuildingChips = false
    }

    /** シートで選んでいる条件の数をボタンに出す */
    private fun updateFilterButton() {
        val n = listOf(filter.connTypes.isNotEmpty(), filter.period != Period.ALL, filter.minDownloadMbps != null, filter.sort != SortOrder.NEWEST)
            .count { it }
        b.filterButton.text = if (n > 0) "絞り込み・$n" else "絞り込み"
    }

    // ---------------------------------------------------------------- 一覧更新

    private fun refresh() {
        refreshJob?.cancel()
        val f = filter
        refreshJob = lifecycleScope.launch {
            val data = withContext(Dispatchers.IO) {
                Snapshot(db.query(f), db.carrierCounts(), db.connTypeCounts(), db.count())
            }
            // 選んでいたキャリア・回線の結果がなくなったら（キャリア変更・削除など）条件から外す
            val pruned = f.copy(
                carriers = f.carriers.filterTo(mutableSetOf()) { c -> data.carriers.any { it.first == c } },
                connTypes = f.connTypes.filterTo(mutableSetOf()) { c -> data.conns.any { it.first == c } },
            )
            if (pruned != f && filter == f) {
                filter = pruned
                refresh()
                return@launch
            }
            results = data.list
            connCounts = data.conns
            rebuildCarrierChips(data.carriers)
            updateFilterButton()
            // 条件が変わったときは一覧を先頭に戻す（並べ替え後に新しい先頭が画面外に隠れないように）
            val conditionChanged = f != lastShownFilter
            lastShownFilter = f
            adapter.submitList(data.list) { if (conditionChanged) b.historyList.scrollToPosition(0) }
            b.emptyText.isVisible = data.list.isEmpty()
            b.emptyText.text = if (data.total == 0) EMPTY_GUIDE else "条件に合う履歴がありません"
            b.summaryText.text = summary(data.list, data.total)
            Log.d(TAG, "query $f -> ${data.list.size}/${data.total} rows, carriers=${data.carriers}")
            updateMarkers()
            if (b.pageStats.isVisible) statsPage.render(results)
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
        val head = "${list.size}件 / 全${total}件"
        if (list.isEmpty()) return head
        val all = Stats.overall(list)
        return "$head　中央値 ↓${SpeedStyle.fmt(all.medDown)} ↑${SpeedStyle.fmt(all.medUp)} Mbps・Ping ${SpeedStyle.fmt(all.medPing)} ms"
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
        val sheet = BottomSheetDialog(this)
        val s = SheetDetailBinding.inflate(layoutInflater)
        sheet.setContentView(s.root)
        val tag = SpeedStyle.carrierTag(r.carrier)
        s.dateTitle.text = dateFmt.format(r.timestamp)
        s.carrierLine.text = "${r.carrier}・${r.connType}"
        s.carrierLine.setCompoundDrawablesRelativeWithIntrinsicBounds(SpeedStyle.carrierBadge(this, tag.label, tag.color), null, null, null)
        s.numbers.addView(statsPage.bigNumber("下り", r.downloadMbps, "Mbps", Metric.DOWNLOAD))
        s.numbers.addView(statsPage.bigNumber("上り", r.uploadMbps, "Mbps", Metric.UPLOAD))
        s.numbers.addView(statsPage.bigNumber("Ping", r.pingMs, "ms", Metric.PING))
        s.infoText.text = buildString {
            if (r.address.isNotBlank()) appendLine("場所：${r.address}")
            if (r.hasLocation) appendLine("座標：%.6f, %.6f".format(Locale.US, r.lat, r.lon)) else appendLine("位置情報なし")
            if (r.memo.isNotBlank()) appendLine("メモ：${r.memo}")
            if (r.isp.isNotBlank()) appendLine("回線事業者：${r.isp}")
            if (r.netPrefix.isNotBlank()) appendLine("ネットワーク：${r.netPrefix}")
            if (r.server.isNotBlank()) appendLine("サーバー：${r.server}")
            if (r.jitterMs > 0) appendLine("ジッター：${SpeedStyle.fmt(r.jitterMs)} ms")
            if (r.sourceId.isNotBlank()) appendLine("結果ID：${r.sourceId}")
        }.trimEnd()
        s.mapAction.isVisible = r.hasLocation
        s.mapAction.setOnClickListener { sheet.dismiss(); showOnMap(r) }
        s.googleMapsAction.isVisible = r.hasLocation
        s.googleMapsAction.setOnClickListener { openUrl("https://www.google.com/maps/search/?api=1&query=${r.lat},${r.lon}") }
        val ooklaId = r.sourceId.removePrefix("ookla:").takeIf { r.sourceId.startsWith("ookla:") }
        s.ooklaAction.isVisible = ooklaId != null
        s.ooklaAction.setOnClickListener { openUrl("https://www.speedtest.net/my-result/a/$ooklaId") }
        s.shareAction.setOnClickListener { shareResult(r, ooklaId) }
        s.memoAction.setOnClickListener { sheet.dismiss(); editMemo(r) }
        s.carrierAction.setOnClickListener { sheet.dismiss(); changeCarrier(r) }
        s.deleteAction.setOnClickListener { sheet.dismiss(); confirmDelete(r) }
        sheet.show()
    }

    private fun showOnMap(r: SpeedResult) {
        focusId = r.id
        b.bottomNav.selectedItemId = R.id.nav_map
    }

    private fun openUrl(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure { toast("開けるアプリが見つかりません") }
    }

    /** 結果を文章で他のアプリに送る（LINE・メモなど） */
    private fun shareResult(r: SpeedResult, ooklaId: String?) {
        val text = buildString {
            appendLine("${dateFmt.format(r.timestamp)}　${r.carrier}（${r.connType}）")
            appendLine("↓ ${SpeedStyle.fmt(r.downloadMbps)} Mbps　↑ ${SpeedStyle.fmt(r.uploadMbps)} Mbps　Ping ${SpeedStyle.fmt(r.pingMs)} ms")
            if (r.address.isNotBlank()) appendLine(r.address)
            if (ooklaId != null) appendLine("https://www.speedtest.net/my-result/a/$ooklaId")
        }.trimEnd()
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "結果を共有"))
    }

    /** 統計の「よく測る場所」：その地名で検索し、地図をその範囲に合わせる */
    private fun showAreaOnMap(area: String) {
        searchJob?.cancel()
        needFit = true
        filter = filter.copy(keyword = area)
        b.searchEdit.setText(area)
        refresh()
        b.bottomNav.selectedItemId = R.id.nav_map
    }

    /** キャリア（SIM）を手動で設定 */
    private fun changeCarrier(r: SpeedResult) {
        val choices = (CarrierGuess.MAJOR + CarrierGuess.BRANDS.values.flatten() +
            listOf(CarrierGuess.WIFI, CarrierGuess.UNKNOWN, "その他（入力）…")).toTypedArray()
        MaterialAlertDialogBuilder(this).setTitle("キャリア・SIMを選択（現在：${r.carrier}）")
            .setItems(choices) { _, which ->
                if (which == choices.lastIndex) askText("キャリア名", "例：IIJmio、mineo") { applyCarrier(r, it) }
                else applyCarrier(r, choices[which])
            }
            .setNegativeButton("キャンセル", null).show()
    }

    /**
     * 変える範囲を選んで保存する。
     * ・同じアドレス帯（SIM 単位）：今後取り込む結果にも自動で使う
     * ・同じネットワーク：今後取り込む結果にも自動で使う
     * ・この1件だけ
     */
    private fun applyCarrier(r: SpeedResult, carrier: String) {
        lifecycleScope.launch {
            val mobile = r.netPrefix.isNotBlank() && CarrierGuess.isMobile(r.connType)
            val pool = if (mobile) CarrierGuess.poolOf(r.netPrefix) else ""
            val scope = withContext(Dispatchers.IO) {
                CarrierScope(
                    poolCount = if (pool.isEmpty()) 0 else db.poolStats().firstOrNull { it.pool == pool }?.count ?: 0,
                    netCount = if (mobile) db.countByPrefix(r.netPrefix) else 0,
                    parent = db.baseCarrierOf(r.id),
                )
            }
            val options = mutableListOf<Pair<String, () -> Unit>>()
            if (scope.poolCount > 1) options += "同じアドレス帯（$pool）の ${scope.poolCount}件すべて（SIM 単位）" to {
                db.saveSimPool(ResultDb.SimPool(pool, carrier, scope.parent, "user"))
                db.applySimPools()
            }
            if (scope.netCount > 1 && scope.netCount != scope.poolCount) options += "同じネットワーク（${r.netPrefix}）の ${scope.netCount}件" to {
                db.saveNetMap(ResultDb.NetMap(r.netPrefix, "", carrier, "user"))
                db.applySimPools()
            }
            options += "この1件だけ" to { db.updateCarrier(r.id, carrier) }
            if (options.size == 1) {
                runDbChange("「$carrier」に変更しました", options.single().second)
                return@launch
            }
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("「$carrier」にする範囲")
                .setItems(options.map { it.first }.toTypedArray()) { _, which ->
                    runDbChange("「$carrier」に変更しました", options[which].second)
                }
                .setNegativeButton("キャンセル", null).show()
        }
    }

    private data class CarrierScope(val poolCount: Int, val netCount: Int, val parent: String)

    private fun runDbChange(done: String?, change: () -> Unit) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { change() }
            done?.let { toast(it) }
            refresh()
            if (b.pageSettings.root.isVisible) renderSettings()
        }
    }

    private fun askText(title: String, hint: String, onOk: (String) -> Unit) {
        val edit = EditText(this).apply { setSingleLine(); this.hint = hint }
        val box = FrameLayout(this).apply {
            val p = (20 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0); addView(edit)
        }
        MaterialAlertDialogBuilder(this).setTitle(title).setView(box)
            .setPositiveButton("OK") { _, _ -> edit.text.toString().trim().takeIf { it.isNotEmpty() }?.let(onOk) }
            .setNegativeButton("キャンセル", null).show()
    }

    private fun editMemo(r: SpeedResult) {
        val edit = EditText(this).apply { setText(r.memo); setSingleLine() }
        val box = FrameLayout(this).apply {
            val p = (20 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0); addView(edit)
        }
        MaterialAlertDialogBuilder(this).setTitle("メモ（検索に使えます）").setView(box)
            .setPositiveButton("保存") { _, _ -> runDbChange(null) { db.updateMemo(r.id, edit.text.toString().trim()) } }
            .setNegativeButton("キャンセル", null).show()
    }

    private fun confirmDelete(r: SpeedResult) {
        MaterialAlertDialogBuilder(this).setTitle("この結果を削除しますか？")
            .setMessage("${dateFmt.format(r.timestamp)}　↓${SpeedStyle.fmt(r.downloadMbps)} Mbps（${r.carrier}）")
            .setPositiveButton("削除") { _, _ -> runDbChange("削除しました") { db.delete(r.id) } }
            .setNegativeButton("キャンセル", null).show()
    }

    private fun confirmDeleteAll() {
        MaterialAlertDialogBuilder(this).setTitle("すべての履歴を削除しますか？")
            .setMessage("このアプリに取り込んだ履歴がすべて消えます（Ookla アプリ側のデータは消えません）。元に戻せません。")
            .setPositiveButton("すべて削除") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { db.deleteAll() }
                    addressTried.clear()
                    needFit = true
                    resetFilter()
                    renderSettings()
                    toast("すべての履歴を削除しました")
                }
            }
            .setNegativeButton("キャンセル", null).show()
    }

    // ---------------------------------------------------------------- 設定

    private fun setupSettings() {
        val s = b.pageSettings
        val themeButtons = mapOf(
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM to R.id.themeSystem,
            AppCompatDelegate.MODE_NIGHT_NO to R.id.themeLight,
            AppCompatDelegate.MODE_NIGHT_YES to R.id.themeDark,
        )
        s.themeToggle.check(themeButtons[App.themeMode(this)] ?: R.id.themeSystem)
        s.themeToggle.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            val mode = themeButtons.entries.first { it.value == id }.key
            if (mode != App.themeMode(this)) App.setThemeMode(this, mode) // 画面が作り直され、検索条件などは引き継ぐ
        }
        s.netLookupSwitch.isChecked = NetLookup.enabled(this)
        s.netLookupSwitch.setOnCheckedChangeListener { _, on ->
            prefs.edit { putBoolean(NetLookup.PREF_KEY, on) }
            if (on) resolveCarriers(showToast = true)
        }
        s.detectSimRow.setOnClickListener { resolveCarriers(showToast = true) }
        s.howtoRow.setOnClickListener { showHowTo() }
        s.importRow.setOnClickListener {
            importLauncher.launch(arrayOf("text/*", "application/csv", "application/vnd.ms-excel", "application/octet-stream"))
        }
        s.exportRow.setOnClickListener {
            exportLauncher.launch("speedtest_history_${SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())}.csv")
        }
        s.deleteAllRow.setOnClickListener { confirmDeleteAll() }
        s.versionText.text = "Speedtest履歴 ${packageManager.getPackageInfo(packageName, 0).versionName}"
    }

    /** SIM の判別：大手キャリアのアドレス帯ごとに、どの SIM として表示しているかを並べる */
    private fun renderSettings() {
        lifecycleScope.launch {
            val (pools, rules) = withContext(Dispatchers.IO) { db.poolStats() to db.simPools().associateBy { it.pool } }
            val box = b.pageSettings.simPoolList
            box.removeAllViews()
            val shown = pools.filter { it.parent in CarrierGuess.BRANDS.keys }
            if (shown.isEmpty()) {
                box.addView(TextView(this@MainActivity).apply {
                    text = "モバイル回線で測った結果を取り込むと、ここにアドレス帯が表示されます。"
                    setTextAppearance(MR.style.TextAppearance_Material3_BodyMedium)
                    val p = (16 * resources.displayMetrics.density).toInt()
                    setPadding(p, p / 2, p, p / 2)
                })
                return@launch
            }
            // SIM を決めた帯と件数の多い帯だけをここに出し、残りはシートで一覧にする
            val inline = (shown.filter { it.pool in rules } + shown.sortedByDescending { it.count }).distinct().take(5)
            for (p in inline) box.addView(poolRow(p, rules[p.pool]) { choosePoolSim(p, rules[p.pool]) })
            if (shown.size > inline.size) {
                box.addView(TextView(this@MainActivity, null, 0, R.style.SettingsRow).apply {
                    text = "すべてのアドレス帯を表示（${shown.size}）"
                    setTextColor(MaterialColors.getColor(b.root, MR.attr.colorPrimary))
                    setOnClickListener { showAllPools(shown, rules) }
                })
            }
        }
    }

    private fun showAllPools(pools: List<ResultDb.PoolStat>, rules: Map<String, ResultDb.SimPool>) {
        val sheet = BottomSheetDialog(this)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.addView(com.google.android.material.bottomsheet.BottomSheetDragHandleView(this))
        for (p in pools) list.addView(poolRow(p, rules[p.pool]) { sheet.dismiss(); choosePoolSim(p, rules[p.pool]) })
        sheet.setContentView(androidx.core.widget.NestedScrollView(this).apply { addView(list) })
        sheet.show()
    }

    private fun poolRow(p: ResultDb.PoolStat, rule: ResultDb.SimPool?, onClick: () -> Unit): View {
        val d = resources.displayMetrics.density
        val sim = rule?.sim ?: p.parent
        val status = when (rule?.source) {
            "device" -> "この端末の SIM で確認済み"
            "user" -> "手動で指定"
            else -> "未指定（IP から ${p.parent} と判定）"
        }
        val tag = SpeedStyle.carrierTag(sim)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * d).toInt()
            setPadding(pad, (10 * d).toInt(), pad, (10 * d).toInt())
            val tv = TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            setBackgroundResource(tv.resourceId)
            addView(TextView(context).apply {
                text = sim
                setTextAppearance(MR.style.TextAppearance_Material3_BodyLarge)
                setTypeface(typeface, Typeface.BOLD)
                compoundDrawablePadding = (8 * d).toInt()
                setCompoundDrawablesRelativeWithIntrinsicBounds(SpeedStyle.carrierBadge(this@MainActivity, tag.label, tag.color), null, null, null)
            })
            addView(TextView(context).apply {
                text = "${p.pool}・${p.count}件（${dayFmt.format(p.firstMs)}〜${dayFmt.format(p.lastMs)}）\n$status"
                setTextAppearance(MR.style.TextAppearance_Material3_BodySmall)
                setTextColor(MaterialColors.getColor(b.root, MR.attr.colorOnSurfaceVariant))
            })
            setOnClickListener { onClick() }
        }
    }

    private fun choosePoolSim(p: ResultDb.PoolStat, rule: ResultDb.SimPool?) {
        val names = (listOf(p.parent) + CarrierGuess.BRANDS[p.parent].orEmpty()).distinct()
        val items = names + "その他（入力）…" + listOfNotNull(rule?.let { "指定を解除" })
        fun save(sim: String) = runDbChange("${p.pool} の ${p.count}件を「$sim」にしました") {
            db.saveSimPool(ResultDb.SimPool(p.pool, sim, p.parent, "user"))
            db.applySimPools()
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("${p.pool} を使う SIM")
            .setItems(items.toTypedArray()) { _, which ->
                when {
                    which < names.size -> save(names[which])
                    which == names.size -> askText("SIM の名前", "例：UQ mobile、mineo") { save(it) }
                    else -> runDbChange("指定を解除しました") {
                        db.deleteSimPool(p.pool)
                        db.applySimPools()
                    }
                }
            }
            .setNegativeButton("キャンセル", null).show()
    }

    // ---------------------------------------------------------------- 地図

    private fun isNightMode() =
        (resources.configuration.uiMode and AndroidConfiguration.UI_MODE_NIGHT_MASK) == AndroidConfiguration.UI_MODE_NIGHT_YES

    private fun setupMap() {
        val map = b.map
        map.setTileSource(TileSourceFactory.MAPNIK) // OpenStreetMap 標準地図
        map.setMultiTouchControls(true)
        map.zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER) // 拡大縮小はピンチ操作で行う
        map.isTilesScaledToDpi = true
        map.minZoomLevel = 4.0
        map.controller.setZoom(5.5)
        map.controller.setCenter(GeoPoint(36.2, 138.25)) // 日本全体
        if (isNightMode()) {
            // 色を反転してから色相を半周戻し、海は青・陸は暗い色の地図にする
            val darkTiles = ColorMatrix(floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f,
            ))
            darkTiles.postConcat(ColorMatrix(floatArrayOf(
                -0.574f, 1.430f, 0.144f, 0f, 0f,
                0.426f, 0.430f, 0.144f, 0f, 0f,
                0.426f, 1.430f, -0.856f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f,
            )))
            map.overlayManager.tilesOverlay.setColorFilter(ColorMatrixColorFilter(darkTiles))
            map.overlayManager.tilesOverlay.loadingBackgroundColor = Color.rgb(28, 30, 34)
            map.overlayManager.tilesOverlay.loadingLineColor = Color.rgb(48, 50, 56)
        }
        map.overlays.add(MapEventsOverlay(object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(p: GeoPoint?): Boolean {
                InfoWindow.closeAllInfoWindowsOn(map); return true
            }
            override fun longPressHelper(p: GeoPoint?) = false
        }))
        map.overlays.add(markerFolder)

        b.metricToggle.check(metricButton(metric))
        b.metricToggle.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            metric = when (id) { R.id.metricUp -> Metric.UPLOAD; R.id.metricPing -> Metric.PING; else -> Metric.DOWNLOAD }
            updateMarkers()
        }
        b.fullscreenButton.setOnClickListener { setMapFullscreen(!mapFullscreen) }
        updateLegend(emptyList())
    }

    private fun metricButton(m: Metric) = when (m) {
        Metric.DOWNLOAD -> R.id.metricDown
        Metric.UPLOAD -> R.id.metricUp
        Metric.PING -> R.id.metricPing
    }

    /** 地図に複数キャリアが出ているとき（キャリア「すべて」など）はキャリア別ラベルを付ける */
    private fun showCarrierTags(located: List<SpeedResult>) = located.map { it.carrier }.distinct().size > 1

    /** 凡例：速度の色分け＋（複数キャリアのとき）キャリアのラベル。見出しのタップで開閉 */
    private fun updateLegend(carriers: List<String>) {
        val legend = b.legend
        legend.removeAllViews()
        val d = resources.displayMetrics.density
        fun swatchRow(label: String, color: Int, badge: String? = null) = TextView(this).apply {
            text = label
            setTextAppearance(MR.style.TextAppearance_Material3_BodySmall)
            compoundDrawablePadding = (6 * d).toInt()
            val sw = if (badge == null) {
                GradientDrawable().apply { setColor(color); cornerRadius = 3 * d; setSize((12 * d).toInt(), (12 * d).toInt()) }
            } else {
                SpeedStyle.carrierBadge(this@MainActivity, badge, color)
            }
            setCompoundDrawablesRelativeWithIntrinsicBounds(sw, null, null, null)
        }
        fun heading(s: String) = TextView(this).apply {
            text = s
            setTextAppearance(MR.style.TextAppearance_Material3_LabelMedium)
        }
        val expanded = prefs.getBoolean("legend", true)
        legend.addView(heading("${metric.label}（${metric.unit}）" + if (expanded) "  ▲" else "  ▼ 凡例"))
        legend.setOnClickListener {
            prefs.edit { putBoolean("legend", !expanded) }
            updateLegend(carriers)
        }
        if (!expanded) return
        for (band in SpeedStyle.bands(metric)) legend.addView(swatchRow(band.label, band.color))
        if (carriers.isNotEmpty()) {
            legend.addView(heading("キャリア").apply { setPadding(0, (6 * d).toInt(), 0, 0) })
            // 多い順に6つまで。残りはまとめる（凡例が地図を覆わないように）
            for (c in carriers.take(6)) {
                val tag = SpeedStyle.carrierTag(c)
                legend.addView(swatchRow(c, tag.color, tag.label))
            }
            if (carriers.size > 6) legend.addView(TextView(this).apply {
                text = "ほか ${carriers.size - 6} 件"
                setTextAppearance(MR.style.TextAppearance_Material3_BodySmall)
            })
        }
    }

    /** 1件ずつ吹き出しマーカーを置く（複数キャリアのときは左端にキャリアのラベル） */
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
        if (needFit) fitToMarkers()
    }

    /** 取り込み直後・場所を選んだときに、表示中の結果がすべて入るように合わせる */
    private fun fitToMarkers() {
        val map = b.map
        val pts = markerFolder.items.filterIsInstance<Marker>().map { it.position }
        if (pts.isEmpty()) return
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

    // ---------------------------------------------------------------- util

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(b.root.windowToken, 0)
        b.searchEdit.clearFocus()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    companion object {
        const val TAG = "SpeedHistory"
        const val EXTRA_IMPORT_MESSAGE = "import_message"
        private val MIN_SPEEDS = listOf<Double?>(null, 10.0, 30.0, 100.0, 300.0, 1000.0)
        private const val EMPTY_GUIDE =
            "まだ履歴がありません。\n\n" +
                "Speedtest（Ookla）アプリで\n" +
                "メニュー →「結果」→ 右上の共有ボタン\n" +
                "→「Speedtest履歴」を選ぶと取り込めます。"

        private const val S_KEYWORD = "keyword"
        private const val S_CARRIERS = "carriers"
        private const val S_CONNS = "conns"
        private const val S_PERIOD = "period"
        private const val S_MIN_DOWN = "min_down"
        private const val S_SORT = "sort"
        private const val S_TAB = "tab"
        private const val S_METRIC = "metric"
        private const val S_STATS_METRIC = "stats_metric"
        private const val S_FULLSCREEN = "fullscreen"
        private const val S_MAP_LAT = "map_lat"
        private const val S_MAP_LON = "map_lon"
        private const val S_MAP_ZOOM = "map_zoom"
    }
}
