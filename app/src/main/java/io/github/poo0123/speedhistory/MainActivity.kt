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
    private var lastShownFilter: HistoryFilter? = null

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
                R.id.action_brands -> showBrandRules()
                R.id.action_net_lookup -> {
                    val on = !it.isChecked
                    it.isChecked = on
                    prefs.edit { putBoolean(NetLookup.PREF_KEY, on) }
                    if (on) resolveCarriers(showToast = true)
                }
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
        b.toolbar.menu.findItem(R.id.action_net_lookup).isChecked = NetLookup.enabled(this)
        b.bottomNav.setOnItemSelectedListener { showTab(it.itemId); true }
        applyLayoutMode()

        refresh()
        handleIncoming(intent)
        resolveCarriers(showToast = false)
    }

    /** 「不明」のキャリアを、記憶した設定と登録情報の調査で埋める（バックグラウンド） */
    private fun resolveCarriers(showToast: Boolean) {
        lifecycleScope.launch {
            val n = runCatching { CarrierResolver.resolve(this@MainActivity) }.getOrDefault(0)
            Log.i(TAG, "carrier resolve updated=$n")
            if (n > 0) refresh()
            if (showToast) toast(if (n > 0) "${n}件のキャリアを判定しました" else "新たに判定できたキャリアはありませんでした")
        }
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
        // 横向きのスマホなど高さが足りないときは、チップ欄を畳んで一覧の場所を確保する（絞り込みボタンで開ける）
        if (changed) b.chipRows.isVisible =
            if (wide && resources.configuration.screenHeightDp < 520) false else prefs.getBoolean("chips", true)
        b.bottomNav.menu.findItem(R.id.nav_map).isVisible = !wide
        b.bottomNav.menu.findItem(R.id.nav_history).title = if (wide) "履歴・地図" else "履歴"
        var tab = b.bottomNav.selectedItemId
        if (wide && tab == R.id.nav_map) { tab = R.id.nav_history; wasOnMap = true }
        if (!wide && changed && wasOnMap && tab == R.id.nav_history) tab = R.id.nav_map
        if (!wide || tab == R.id.nav_stats) wasOnMap = false
        if (b.bottomNav.selectedItemId != tab) b.bottomNav.selectedItemId = tab else showTab(tab)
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

    /** 絞り込みを変えても地図の位置・拡大率はそのまま（全体を見るときは「全件表示」ボタン） */
    private fun updateFilter(f: HistoryFilter) {
        filter = f
        refresh()
    }

    private fun resetFilter() {
        filter = HistoryFilter()
        b.searchEdit.setText("")
        (0 until b.periodChips.childCount).map { b.periodChips.getChildAt(it) }
            .firstOrNull { it.tag == Period.ALL }?.let { (it as Chip).isChecked = true }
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
            if (checked) { apply(emptySet()); refresh() } else if (current().isEmpty()) all.isChecked = true
        }
        group.addView(all)
        for ((name, count) in items) {
            val chip = newChip(group, "$name ($count)").apply { tag = name; isChecked = name in selected }
            chip.setOnCheckedChangeListener { _, checked ->
                if (rebuildingChips) return@setOnCheckedChangeListener
                apply(if (checked) current() + name else current() - name)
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
            rebuildDynamicChips(data.carriers, data.conns)
            // 条件が変わったときは一覧を先頭に戻す（並べ替え後に新しい先頭が画面外に隠れないように）
            val conditionChanged = f != lastShownFilter
            lastShownFilter = f
            adapter.submitList(data.list) { if (conditionChanged) b.historyList.scrollToPosition(0) }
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
            if (r.netPrefix.isNotBlank()) appendLine("ネットワーク：${r.netPrefix}")
            appendLine()
            if (r.address.isNotBlank()) appendLine("場所：${r.address}")
            if (r.hasLocation) appendLine("座標：%.6f, %.6f".format(Locale.US, r.lat, r.lon)) else appendLine("位置情報なし")
            if (r.memo.isNotBlank()) appendLine("メモ：${r.memo}")
            if (r.sourceId.isNotBlank()) appendLine("結果ID：${r.sourceId}")
        }
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(dateFmt.format(r.timestamp))
            .setMessage(msg.trimEnd())
            .setNeutralButton("編集…") { _, _ ->
                MaterialAlertDialogBuilder(this).setItems(arrayOf("メモを編集", "キャリアを変更")) { _, which ->
                    if (which == 0) editMemo(r) else changeCarrier(r)
                }.show()
            }
            .setNegativeButton("削除") { _, _ -> confirmDelete(r) }
        if (r.hasLocation) dlg.setPositiveButton("地図で表示") { _, _ ->
            focusId = r.id
            if (isWide && b.contentRow.isVisible) applyMapFocusOrFit()
            else b.bottomNav.selectedItemId = if (isWide) R.id.nav_history else R.id.nav_map
        } else dlg.setPositiveButton("閉じる", null)
        dlg.show()
    }

    /** キャリアを手動で設定。同じネットワークの結果にもまとめて適用し、今後の取り込みでも使う */
    private fun changeCarrier(r: SpeedResult) {
        val choices = (CarrierGuess.MAJOR + CarrierGuess.BRANDS.values.flatten() +
            listOf(CarrierGuess.WIFI, CarrierGuess.UNKNOWN, "その他（入力）…")).toTypedArray()
        MaterialAlertDialogBuilder(this).setTitle("キャリアを選択（現在：${r.carrier}）")
            .setItems(choices) { _, which ->
                if (which == choices.lastIndex) {
                    val edit = EditText(this).apply { setSingleLine(); hint = "例：IIJmio、mineo" }
                    val box = FrameLayout(this).apply {
                        val p = (20 * resources.displayMetrics.density).toInt()
                        setPadding(p, p / 2, p, 0); addView(edit)
                    }
                    MaterialAlertDialogBuilder(this).setTitle("キャリア名").setView(box)
                        .setPositiveButton("OK") { _, _ ->
                            edit.text.toString().trim().takeIf { it.isNotEmpty() }?.let { applyCarrier(r, it) }
                        }
                        .setNegativeButton("キャンセル", null).show()
                } else applyCarrier(r, choices[which])
            }
            .setNegativeButton("キャンセル", null).show()
    }

    // ---------------------------------------------------------------- サブブランドの期間ルール

    private val dayFmt get() = SimpleDateFormat("yyyy/MM/dd", Locale.JAPAN)

    /** 設定済みのルール一覧（タップで削除）と追加 */
    private fun showBrandRules() {
        lifecycleScope.launch {
            val rules = withContext(Dispatchers.IO) { db.brandRules() }
            val dlg = MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("サブブランド（povo・ahamo など）")
                .setPositiveButton("追加") { _, _ -> addBrandRule() }
                .setNegativeButton("閉じる", null)
            if (rules.isEmpty()) {
                dlg.setMessage(
                    "povo・UQ mobile は au と、ahamo・irumo は docomo と、LINEMO・Y!mobile は SoftBank と同じ回線を使うため、" +
                        "IPアドレスからは見分けられません。\n\n使っていた期間を指定すると、その期間の結果をサブブランド名で表示します（あとから取り込む結果にも適用）。"
                )
            } else {
                val labels = rules.map { r ->
                    val end = if (r.endMs == Long.MAX_VALUE) "現在" else dayFmt.format(r.endMs - 1)
                    "${r.brand}　（${r.parent} の ${dayFmt.format(r.startMs)}〜$end）"
                }.toTypedArray()
                dlg.setItems(labels) { _, which -> confirmDeleteBrandRule(rules[which]) }
            }
            dlg.show()
        }
    }

    private fun addBrandRule() {
        val parents = CarrierGuess.BRANDS.keys.toTypedArray()
        MaterialAlertDialogBuilder(this).setTitle("どのキャリアの結果？（親会社）")
            .setItems(parents) { _, p ->
                val parent = parents[p]
                val brands = (CarrierGuess.BRANDS[parent].orEmpty() + "その他（入力）…").toTypedArray()
                MaterialAlertDialogBuilder(this).setTitle("使っていたブランド")
                    .setItems(brands) { _, b ->
                        if (b == brands.lastIndex) askText("ブランド名", "例：mineo、日本通信SIM") { pickBrandPeriod(parent, it) }
                        else pickBrandPeriod(parent, brands[b])
                    }.show()
            }.show()
    }

    /** 開始日 → 終了日（または今も使っている）を選んでルールを保存 */
    private fun pickBrandPeriod(parent: String, brand: String) {
        lifecycleScope.launch {
            val range = withContext(Dispatchers.IO) { db.dateRange(parent) }
            val cal = java.util.Calendar.getInstance().apply { timeInMillis = range?.first ?: System.currentTimeMillis() }
            toast("$brand を使い始めた日を選んでください")
            android.app.DatePickerDialog(this@MainActivity, { _, y, m, d ->
                val start = startOfDay(y, m, d)
                MaterialAlertDialogBuilder(this@MainActivity).setTitle("$brand の終了日")
                    .setItems(arrayOf("今も使っている", "終了日を選ぶ")) { _, w ->
                        if (w == 0) saveBrandRule(parent, brand, start, Long.MAX_VALUE)
                        else {
                            val c2 = java.util.Calendar.getInstance()
                            android.app.DatePickerDialog(this@MainActivity, { _, y2, m2, d2 ->
                                val end = startOfDay(y2, m2, d2) + 24 * 3600 * 1000L // その日の終わりまで
                                if (end <= start) toast("終了日は開始日より後にしてください")
                                else saveBrandRule(parent, brand, start, end)
                            }, c2.get(java.util.Calendar.YEAR), c2.get(java.util.Calendar.MONTH), c2.get(java.util.Calendar.DAY_OF_MONTH)).show()
                        }
                    }.show()
            }, cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH), cal.get(java.util.Calendar.DAY_OF_MONTH)).show()
        }
    }

    private fun startOfDay(y: Int, m: Int, d: Int) = java.util.Calendar.getInstance().apply {
        clear(); set(y, m, d, 0, 0, 0)
    }.timeInMillis

    private fun saveBrandRule(parent: String, brand: String, start: Long, end: Long) {
        lifecycleScope.launch {
            val n = withContext(Dispatchers.IO) {
                db.addBrandRule(ResultDb.BrandRule(parent = parent, brand = brand, startMs = start, endMs = end))
                db.applyBrandRules()
            }
            Log.i(TAG, "brand rule $brand ($parent) ${dayFmt.format(start)}- -> brand rows=$n")
            toast("$parent の結果のうち期間内のものを「$brand」にしました（サブブランド合計 ${n}件）")
            refresh()
        }
    }

    private fun confirmDeleteBrandRule(r: ResultDb.BrandRule) {
        MaterialAlertDialogBuilder(this).setTitle("このルールを削除しますか？")
            .setMessage("「${r.brand}」の表示をやめて、${r.parent} に戻します。")
            .setPositiveButton("削除") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { db.deleteBrandRule(r.id); db.applyBrandRules() }
                    refresh()
                }
            }
            .setNegativeButton("キャンセル", null).show()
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

    private fun applyCarrier(r: SpeedResult, carrier: String) {
        lifecycleScope.launch {
            val same = if (r.netPrefix.isNotBlank() && CarrierGuess.isMobile(r.connType))
                withContext(Dispatchers.IO) { db.countByPrefix(r.netPrefix) } else 0
            if (same <= 1) {
                withContext(Dispatchers.IO) { db.updateCarrier(r.id, carrier) }
                refresh()
                return@launch
            }
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("同じ回線の結果にも適用しますか？")
                .setMessage("この結果と同じネットワーク（${r.netPrefix}）で測った ${same}件をすべて「$carrier」にします。今後取り込む結果にも自動で使います。")
                .setPositiveButton("${same}件に適用") { _, _ ->
                    lifecycleScope.launch {
                        val n = withContext(Dispatchers.IO) {
                            db.saveNetMap(ResultDb.NetMap(r.netPrefix, r.isp, carrier, "user"))
                            db.applyNetMaps()
                        }
                        toast("${n}件のキャリアを「$carrier」にしました")
                        refresh()
                    }
                }
                .setNeutralButton("この1件だけ") { _, _ ->
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) { db.updateCarrier(r.id, carrier) }
                        refresh()
                    }
                }
                .setNegativeButton("キャンセル", null).show()
        }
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
        // 見出しをタップで開閉（地図を広く使えるように。状態は記憶する）
        val expanded = prefs.getBoolean("legend", true)
        legend.addView(text("${metric.label}（${metric.unit}）" + if (expanded) "  ▲" else "  ▼ 凡例",
            com.google.android.material.R.style.TextAppearance_Material3_LabelMedium))
        legend.setOnClickListener {
            prefs.edit { putBoolean("legend", !expanded) }
            updateLegend(carriers)
        }
        if (!expanded) return
        for (band in SpeedStyle.bands(metric)) legend.addView(swatchRow(band.label, band.color))
        if (carriers.isNotEmpty()) {
            legend.addView(text("キャリア", com.google.android.material.R.style.TextAppearance_Material3_LabelMedium).apply {
                setPadding(0, (6 * d).toInt(), 0, 0)
            })
            // 多い順に6つまで。残りはまとめる（凡例が地図を覆わないように）
            for (c in carriers.take(6)) {
                val tag = SpeedStyle.carrierTag(c)
                legend.addView(swatchRow(c, tag.color, tag.label))
            }
            if (carriers.size > 6) legend.addView(text("ほか ${carriers.size - 6} 件", com.google.android.material.R.style.TextAppearance_Material3_BodySmall))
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

    private var statsMetric = Metric.DOWNLOAD

    /** 現在の検索条件に合う結果を、キャリア・回線・時間帯・場所・月ごとに比べる */
    private fun renderStats() {
        val box = b.statsContainer
        box.removeAllViews()
        val list = results
        val d = resources.displayMetrics.density
        if (list.isEmpty()) {
            box.addView(text("条件に合う履歴がありません", com.google.android.material.R.style.TextAppearance_Material3_BodyLarge).apply {
                gravity = Gravity.CENTER; setPadding(0, (48 * d).toInt(), 0, 0)
            })
            return
        }

        // 比べる指標の切り替え
        box.addView(ChipGroup(this).apply {
            isSingleSelection = true
            isSelectionRequired = true
            Metric.entries.forEach { m ->
                addView(newChip(this, "${m.label}で比べる").apply {
                    isChecked = m == statsMetric
                    setOnCheckedChangeListener { _, checked -> if (checked && statsMetric != m) { statsMetric = m; renderStats() } }
                })
            }
        })

        // 全体のまとめ（大きな数字）
        val all = Stats.overall(list)
        box.addView(card {
            addView(text("${list.size}件の中央値（絞り込み条件に連動）", com.google.android.material.R.style.TextAppearance_Material3_LabelMedium).apply {
                setTextColor(muted())
            })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, (8 * d).toInt(), 0, 0)
                addView(bigNumber("下り", SpeedStyle.fmt(all.medDown), "Mbps", SpeedStyle.color(Metric.DOWNLOAD, all.medDown)))
                addView(bigNumber("上り", SpeedStyle.fmt(all.medUp), "Mbps", SpeedStyle.color(Metric.UPLOAD, all.medUp)))
                addView(bigNumber("Ping", SpeedStyle.fmt(all.medPing), "ms", SpeedStyle.color(Metric.PING, all.medPing)))
            })
        })

        section("キャリア別", "タップするとそのキャリアで絞り込み", Stats.byCarrier(list)) { g ->
            updateFilter(filter.copy(carriers = setOf(g.label)))
            b.bottomNav.selectedItemId = R.id.nav_history
        }
        section("回線別", "タップするとその回線で絞り込み", Stats.byConn(list)) { g ->
            updateFilter(filter.copy(connTypes = setOf(g.label)))
            b.bottomNav.selectedItemId = R.id.nav_history
        }
        section("時間帯別", null, Stats.byHour(list), null)
        val areas = Stats.byArea(list, 10)
        if (areas.isNotEmpty()) section("よく測る場所（上位${areas.size}）", "タップするとその場所を地図で表示", areas) { g ->
            needFit = true // その場所に地図を合わせる
            b.searchEdit.setText(g.label)
            b.bottomNav.selectedItemId = if (isWide) R.id.nav_history else R.id.nav_map
        }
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
        val d = resources.displayMetrics.density
        val m = statsMetric
        val values = groups.map { it.value(m) }.filter { !it.isNaN() }
        val max = values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        val best = if (groups.size > 1) (if (m == Metric.PING) values.minOrNull() else values.maxOrNull()) else null
        b.statsContainer.addView(card {
            addView(text(title, com.google.android.material.R.style.TextAppearance_Material3_TitleMedium))
            addView(text(
                listOfNotNull("${m.label}の中央値（${m.unit}）", hint).joinToString("・"),
                com.google.android.material.R.style.TextAppearance_Material3_BodySmall
            ).apply { setTextColor(muted()); setPadding(0, 0, 0, (6 * d).toInt()) })
            for (g in groups) {
                val v = g.value(m)
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = (48 * d).toInt()
                    setPadding(0, (4 * d).toInt(), 0, (4 * d).toInt())
                    if (onClick != null) {
                        val tv = android.util.TypedValue()
                        theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                        setBackgroundResource(tv.resourceId)
                        setOnClickListener { onClick(g) }
                    }
                }
                // 名前と件数
                row.addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.36f)
                    addView(text(g.label, com.google.android.material.R.style.TextAppearance_Material3_LabelLarge).apply {
                        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    addView(text("${g.count}件", com.google.android.material.R.style.TextAppearance_Material3_BodySmall).apply { setTextColor(muted()) })
                })
                // 棒グラフ（薄い下地の上に色付きの棒）
                row.addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(0, (14 * d).toInt(), 0.44f).apply { marginEnd = (8 * d).toInt() }
                    background = GradientDrawable().apply { setColor(track()); cornerRadius = 7 * d }
                    val frac = if (v.isNaN()) 0f else (v / max).coerceIn(0.03, 1.0).toFloat()
                    addView(View(context).apply {
                        background = GradientDrawable().apply { setColor(SpeedStyle.color(m, v)); cornerRadius = 7 * d }
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, frac)
                    })
                    addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1 - frac) })
                })
                // 中央値（一番良いものに★）
                row.addView(text((if (best != null && v == best) "★" else "") + SpeedStyle.fmt(v),
                    com.google.android.material.R.style.TextAppearance_Material3_TitleMedium).apply {
                    setTypeface(typeface, Typeface.BOLD)
                    gravity = Gravity.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.2f)
                })
                addView(row)
            }
        })
    }

    private fun card(build: LinearLayout.() -> Unit): View {
        val d = resources.displayMetrics.density
        return com.google.android.material.card.MaterialCardView(this, null, com.google.android.material.R.attr.materialCardViewOutlinedStyle).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = (12 * d).toInt() }
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                val p = (14 * d).toInt()
                setPadding(p, p, p, p)
                build()
            })
        }
    }

    private fun bigNumber(label: String, value: String, unit: String, color: Int) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        addView(text(label, com.google.android.material.R.style.TextAppearance_Material3_LabelMedium).apply { setTextColor(muted()) })
        addView(text(value, com.google.android.material.R.style.TextAppearance_Material3_HeadlineMedium).apply {
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color)
        })
        addView(text(unit, com.google.android.material.R.style.TextAppearance_Material3_BodySmall).apply { setTextColor(muted()) })
    }

    private fun muted() = com.google.android.material.color.MaterialColors.getColor(b.root, com.google.android.material.R.attr.colorOnSurfaceVariant)
    private fun track() = com.google.android.material.color.MaterialColors.getColor(b.root, com.google.android.material.R.attr.colorSurfaceVariant)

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
