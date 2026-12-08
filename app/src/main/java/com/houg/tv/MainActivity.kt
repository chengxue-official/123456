package com.houg.tv

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.houg.tv.net.NetClient
import com.houg.tv.util.AppLog
import com.houg.tv.update.UpdateDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 首页（HOUG CINEMA 影院流）：
 * mast 品牌行 + 顶部 dock + RecyclerView 内容流（Hero / 继续观看 / 今日热播 / 新上架）。
 * 内容流与新上架共用一个 GridLayoutManager——整行区块 span=列数，
 * 网格卡片 span=1（见 HomeAdapter.gridStartPosition）。
 */
class MainActivity : AppCompatActivity() {

    /** 全局 density/字号缩放（1280×720dp 设计画布），见 UiScale.warp */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(UiScale.warp(newBase))
    }

    /** 刷短剧游标（跨会话续翻，避免每次从第一页取到同一批） */
    private val PREF_FEED = "houg_feed"
    private val KEY_FEED_OFFSET = "offset"
    private val KEY_FEED_SESSION = "session"
    /** 一次起刷最多凑多少部 */
    private val FEED_TARGET_SIZE = 8
    /** 最多翻几页（防止一页页翻太久） */
    private val FEED_MAX_PAGES = 4

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    /** 首页首屏请求抢跑（onCreate 先发，loadPage 直接收结果）。

     * 实测「启动完成 → catalog 请求发出」=150/222ms，这断时间全被 setContentView+网格装配占着；
     * 请求提前到布局之前发出，首屏数据即可提前同样多的时间到手。 */
    private var earlyCatalog: kotlinx.coroutines.CompletableDeferred<NetClient.CatalogPage?>? = null
    private lateinit var adapter: HomeAdapter
    private lateinit var recycler: RecyclerView
    private lateinit var progress: View
    private lateinit var statusText: TextView

    /* ==================== 首页时钟 ==================== */

    private lateinit var clockText: TextView
    private val clockHandler = Handler(Looper.getMainLooper())
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    /** 每分钟刷新一次：延时对齐到整分，不逐秒空转 */
    private val clockTick = object : Runnable {
        override fun run() {
            clockText.text = clockFormat.format(Date())
            clockHandler.postDelayed(this, 60_000L - System.currentTimeMillis() % 60_000L)
        }
    }

    private var nextOffset = 0
    private var sessionId = ""
    private var hasMore = false
    private var loading = false
    /** Hero 出现后把首焦点交给「立即播放」，只做一次 */
    private var heroFocused = false
    /** 今日热播只拉一次；设置里关掉再打开时补拉 */
    private var hotRequested = false
    /** 设置页「字体大小 / 封面大小」的当前值：用于回首页时判断是否需要重建 */
    private var fontScaleApplied = 0f
    private var coverScaleApplied = 0f
    /** 创建时的 UI 形态（auto/tv/phone）：设置页切换后回首页要按新形态重建 */
    private var uiModeApplied = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 首屏数据抢跑：请求先发、布局后做（inflate+网格装配占主线程 150~220ms）。
        if (recEnabled(SettingsActivity.REC_NEW)) {
            val gate = kotlinx.coroutines.CompletableDeferred<NetClient.CatalogPage?>()
            earlyCatalog = gate
            scope.launch(Dispatchers.IO) {
                try {
                    gate.complete(App.netClient.catalog("short_play", "default", 0, ""))
                } catch (e: Exception) {
                    gate.complete(null)
                }
            }
        }
        UiScale.applyImmersive(this)
        setContentView(R.layout.activity_main)
        // [接口自检] am start ... --ez eptest true 触发，结果见 logcat -s EpTest
        if (intent?.getBooleanExtra("eptest", false) == true) {
            com.houg.tv.net.EndpointSelfTest.run(this)
        }
        // 配置要求的最低客户端版本：不满足提示升级，而不是白屏
        if (com.houg.tv.net.EndpointConfig.clientTooOld(BuildConfig.VERSION_CODE)) {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("需要更新")
                .setMessage("当前版本过低（要求 " + com.houg.tv.net.EndpointConfig.minClient() + "），请更新后使用。")
                .setPositiveButton("知道了", null)
                .show()
        }
        // 手机端触控目标：40dp 搜索/工具按钮抬到 48dp（TV 不生效）
        UiScale.enforceTouchTargets(findViewById(android.R.id.content))

        progress = findViewById(R.id.progress)
        statusText = findViewById(R.id.status_text)
        recycler = findViewById(R.id.recycler)
        clockText = findViewById(R.id.clock_text)

        // 记录本次创建时的字号/封面系数与 UI 形态（onResume 据此判断设置页是否改过）
        fontScaleApplied = UiScale.userFontBoost(this)
        coverScaleApplied = UiScale.userCoverScale(this)
        uiModeApplied = UiScale.uiMode(this)

        applyPageInsets()

        adapter = HomeAdapter(
            onHeroPlay = { openDetail(it) },
            onToggleFavorite = { toggleFavorite(it) },
            onDramaClick = { openDetail(it) }
        )
        setupGrid()
        recycler.adapter = adapter
        recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val lm = rv.layoutManager as? GridLayoutManager ?: return
                val last = lm.findLastVisibleItemPosition()
                if (last >= adapter.itemCount - 6 && hasMore && !loading) {
                    loadPage(false)
                }
            }
        })

        setupMast()
        setupDock()

        // 启动时静默检查更新：只有真有新版本才弹窗，没更新/断网完全无感。
        // 延迟 1.5s 让首页先出画，避免弹窗盖在还在转圈的列表上。
        recycler.postDelayed({ UpdateDialog.checkOnLaunch(this, scope) }, 1500L)

        if (recEnabled(SettingsActivity.REC_CONTINUE)) {
            adapter.setContinue(App.watchHistory.list().take(continueCount()))
        }
        // 首屏快照：上次首屏数据先出画（网络回来后由 loadPage(true) 覆盖），
        // 把「骨架 + 转圈等 catalog（实测 473~618ms）」变成「骨架 + 已有内容」。
        if (recEnabled(SettingsActivity.REC_NEW)) renderHomeSnapshot()
        if (recEnabled(SettingsActivity.REC_HOT)) loadHot()
        if (recEnabled(SettingsActivity.REC_NEW)) loadPage(true)
    }

    /**
     * 页面安全边距：手机 24dp / TV 64dp（overscan 5% 安全区）。
     * 用代码设置而非资源限定符——AppCompat 重建 Resources 时会把 warp 强设的
     * uiMode 打回系统值，values-television 在 Activity 层不生效，见 UiScale.isTv。
     */
    private fun applyPageInsets() {
        val h = UiScale.pageH(this)
        findViewById<View>(R.id.mast).setPadding(h, UiScale.pageTop(this), h, 0)
        findViewById<View>(R.id.dock_row).setPadding(h, 0, h, 0)
        if (UiScale.isTv(this)) {
            // dock 已移到 mast 下方（顶部），底部不再需要留 overscan 边；
            // 改为给内容流垫底，避免 TV overscan 裁掉最后一行卡片。
            recycler.setPadding(h, 0, h, UiScale.pageTop(this))
        } else {
            recycler.setPadding(h, 0, h, 0)
            // 原型 body.m：手机 mast 只留品牌 + 搜索，避免交流群文案把按钮挤出屏
            findViewById<View>(R.id.brand_sub).visibility = View.GONE
            findViewById<View>(R.id.community_hint).visibility = View.GONE
        }
    }

    /**
     * 网格装配：列数按可用宽与目标卡宽自动算（gridPlan），尺寸变化时重算并替换
     * layoutManager。区块整行 + 网格卡片混排，间距用自写 ItemDecoration——
     * Ui.GridSpacingDecoration 按 pos % spanCount 定列，遇到整行会错位。
     */
    private fun setupGrid() {
        recycler.layoutManager = GridLayoutManager(this, 6).apply {
            spanSizeLookup = spanLookup()
        }
        recycler.addItemDecoration(gridDecoration())
        // 布局过程里不能同步换 layoutManager，必须 post；手机冷启动会先横后竖测两遍
        recycler.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            recycler.post { recomputeSpan() }
        }
        recycler.post { recomputeSpan() }
    }

    private fun spanLookup() = object : GridLayoutManager.SpanSizeLookup() {
        override fun getSpanSize(position: Int): Int {
            val span = (recycler.layoutManager as? GridLayoutManager)?.spanCount ?: 6
            return if (adapter.isGridRow(position)) 1 else span
        }
    }

    private fun gridDecoration(): RecyclerView.ItemDecoration {
        val gapPx = UiScale.gapPx(this)
        return object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(
                outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State
            ) {
                val pos = parent.getChildAdapterPosition(view)
                if (pos == RecyclerView.NO_POSITION) return
                val lm = parent.layoutManager as? GridLayoutManager ?: return
                val start = adapter.gridStartPosition()
                if (pos < start) return
                val idx = pos - start
                outRect.left = if (idx % lm.spanCount == 0) 0 else gapPx
                outRect.top = if (idx >= lm.spanCount) gapPx else 0
            }
        }
    }

    private fun recomputeSpan() {
        val avail = recycler.width - recycler.paddingLeft - recycler.paddingRight
        if (avail <= 0) return
        val gapPx = UiScale.gapPx(this)
        val targetPx = (UiScale.coverWidthDp(this) * resources.displayMetrics.density).toInt()
        val plan = gridPlan(avail, gapPx, targetPx, 2, 12)
        val lm = recycler.layoutManager as? GridLayoutManager
        if (lm == null || lm.spanCount != plan.columns) {
            recycler.layoutManager = GridLayoutManager(this, plan.columns).apply {
                spanSizeLookup = spanLookup()
            }
        }
    }

    /* ==================== mast ==================== */

    private fun setupMast() {
        findViewById<View>(R.id.btn_search).setOnClickListener {
            startActivity(Intent(this, SearchActivity::class.java))
        }
        findViewById<View>(R.id.btn_update).setOnClickListener {
            UpdateDialog.start(this, scope)
        }
        // 焦点微放大：遥控器进出焦点时有反馈，避免「只有描边变化」的死板感
        listOf(R.id.btn_search, R.id.btn_update)
            .forEach { attachFocusScale(findViewById(it)) }
    }

    /** 聚焦放大到 1.06 倍、失焦回落，并置顶避免被相邻卡片压住 */
    private fun attachFocusScale(view: View) {
        view.setOnFocusChangeListener { v, hasFocus ->
            v.animate()
                .scaleX(if (hasFocus) 1.06f else 1f)
                .scaleY(if (hasFocus) 1.06f else 1f)
                .setDuration(140)
                .start()
            v.translationZ = if (hasFocus) 8f else 0f
        }
    }

    /* ==================== dock ==================== */

    private fun setupDock() {
        val actions = mapOf<String, () -> Unit>(
            "home" to { recycler.smoothScrollToPosition(0) },
            // 刷短剧：抖音式连续流，一键进播放页开刷（无需选剧）
            "feed" to { openFeed() },
            "recommend" to { startActivity(Intent(this, RecommendActivity::class.java)) },
            "category" to { startActivity(Intent(this, CategoryActivity::class.java)) },
            "rank" to { startActivity(Intent(this, RankActivity::class.java)) },
            "search" to { startActivity(Intent(this, SearchActivity::class.java)) },
            "fav" to {
                startActivity(
                    Intent(this, HistoryActivity::class.java)
                        .putExtra(HistoryActivity.EXTRA_TAB, HistoryActivity.TAB_FAVORITE)
                )
            },
            "history" to {
                startActivity(
                    Intent(this, HistoryActivity::class.java)
                        .putExtra(HistoryActivity.EXTRA_TAB, HistoryActivity.TAB_HISTORY)
                )
            },
            // 设置入口：播放偏好 / 外观形态 / 内容推荐 / 系统高级
            "settings" to { startActivity(Intent(this, SettingsActivity::class.java)) },
            "profile" to { startActivity(Intent(this, ProfileActivity::class.java)) }
        )
        data class DockEntry(val key: String, val itemId: Int, val labelId: Int, val barId: Int)
        listOf(
            DockEntry("home", R.id.dock_home, R.id.dock_home_label, R.id.dock_home_bar),
            DockEntry("feed", R.id.dock_feed, R.id.dock_feed_label, R.id.dock_feed_bar),
            DockEntry("recommend", R.id.dock_recommend, R.id.dock_recommend_label, R.id.dock_recommend_bar),
            DockEntry("category", R.id.dock_category, R.id.dock_category_label, R.id.dock_category_bar),
            DockEntry("rank", R.id.dock_rank, R.id.dock_rank_label, R.id.dock_rank_bar),
            DockEntry("search", R.id.dock_search, R.id.dock_search_label, R.id.dock_search_bar),
            DockEntry("fav", R.id.dock_fav, R.id.dock_fav_label, R.id.dock_fav_bar),
            DockEntry("history", R.id.dock_history, R.id.dock_history_label, R.id.dock_history_bar),
            DockEntry("settings", R.id.dock_settings, R.id.dock_settings_label, R.id.dock_settings_bar),
            DockEntry("profile", R.id.dock_profile, R.id.dock_profile_label, R.id.dock_profile_bar)
        ).forEach { entry ->
            val item = findViewById<View>(entry.itemId)
            val label = item.findViewById<TextView>(entry.labelId)
            val bar = item.findViewById<View>(entry.barId)
            item.setOnClickListener { actions[entry.key]?.invoke() }
            item.setOnFocusChangeListener { _, hasFocus ->
                label.setTextColor(
                    ContextCompat.getColor(
                        this, if (hasFocus) R.color.bone else R.color.faint
                    )
                )
                // 首页是当前页，指示条常亮
                bar.visibility =
                    if (hasFocus || entry.key == "home") View.VISIBLE else View.INVISIBLE
            }
        }
    }

    /* ==================== 刷短剧入口 ==================== */

    /** 防抖：推荐流请求进行中时忽略重复触发 */
    private var feedOpening = false

    /**
     * 刷短剧（抖音式连续流）：拉一条推荐流，把剧名列表交给 PlayerActivity 的
     * feed 模式——进去就是全屏正片，一部播完自动接下一部，上下键跨剧切换。
     * 每次进入随机重排，才有「刷」的新鲜感。
     */
    private fun openFeed() {
        if (feedOpening) return
        feedOpening = true
        progress.visibility = View.VISIBLE
        scope.launch {
            try {
                // 游标持久化：每次都从第 1 页取的话，取到的永远是同一批（早已刷过的），
                // 过滤后剩不下新剧，就会一路走到「全是历史」的兜底。这里接着上次的位置往后翻。
                val prefs = getSharedPreferences(PREF_FEED, MODE_PRIVATE)
                val watched = runCatching {
                    App.watchHistory.list().map { it.seriesId }.toSet()
                }.getOrDefault(emptySet())
                val genre = SettingsActivity.feedGenreKey(this@MainActivity)

                val picked = withContext(Dispatchers.IO) {
                    var off = prefs.getInt(KEY_FEED_OFFSET, 0)
                    var sess = prefs.getString(KEY_FEED_SESSION, "").orEmpty()
                    val collected = ArrayList<NetClient.Drama>()
                    var fallback: NetClient.Drama? = null
                    var pages = 0
                    var hasMore = true
                    while (collected.size < FEED_TARGET_SIZE && pages < FEED_MAX_PAGES && hasMore) {
                        val page = App.netClient.recommend(off, sess, genre)
                        pages++
                        hasMore = page.hasMore
                        off = page.nextOffset
                        sess = page.sessionId
                        val batch = page.dramas.filter { it.id.isNotEmpty() }
                        if (fallback == null) fallback = batch.firstOrNull()
                        // 只收没看过的；已看过的丢掉（不再用「不够 3 部就保留全集」的兜底）
                        for (d in batch) {
                            if (d.id in watched) continue
                            if (collected.any { it.id == d.id }) continue
                            collected.add(d)
                        }
                    }
                    prefs.edit()
                        .putInt(KEY_FEED_OFFSET, off)
                        .putString(KEY_FEED_SESSION, sess)
                        .apply()
                    AppLog.d("MainActivity", "刷短剧候选 未看过=" + collected.size
                            + "（翻页 " + pages + " 次，历史 " + watched.size + " 部）")
                    if (collected.isEmpty()) listOfNotNull(fallback) else collected
                }

                if (picked.isEmpty()) {
                    Toast.makeText(this@MainActivity, R.string.feed_empty, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                // 口味记忆：命中用户常刷标签的排前面（只改顺序）
                val topTags = com.houg.tv.data.FeedTaste.top(this@MainActivity)
                val ordered = picked.shuffled()
                    .sortedByDescending { d -> d.tags.count { it in topTags } }
                startActivity(
                    Intent(this@MainActivity, PlayerActivity::class.java)
                        .putStringArrayListExtra(
                            PlayerActivity.EXTRA_FEED_IDS, ArrayList(ordered.map { it.id }))
                        .putStringArrayListExtra(
                            PlayerActivity.EXTRA_FEED_TITLES, ArrayList(ordered.map { it.title }))
                        .putStringArrayListExtra(
                            PlayerActivity.EXTRA_FEED_COVERS, ArrayList(ordered.map { it.cover }))
                        .putStringArrayListExtra(
                            PlayerActivity.EXTRA_FEED_TAGS,
                            ArrayList(ordered.map { it.tags.joinToString("|") }))
                        .putExtra(PlayerActivity.EXTRA_FEED_INDEX, 0)
                        .putExtra(PlayerActivity.EXTRA_FEED_OFFSET, prefs.getInt(KEY_FEED_OFFSET, 0))
                        .putExtra(PlayerActivity.EXTRA_FEED_SESSION,
                            prefs.getString(KEY_FEED_SESSION, "").orEmpty())
                )
            } catch (e: Throwable) {
                AppLog.e("MainActivity", "刷短剧起刷失败", e)
                Toast.makeText(this@MainActivity, R.string.feed_load_failed, Toast.LENGTH_SHORT).show()
            } finally {
                feedOpening = false
                progress.visibility = View.GONE
            }
        }
    }

    /* ==================== 数据 ==================== */

    /** 首屏快照：只存 id/title/cover，冷启动先出画（网络回来后再被真实数据覆盖）。 */
    private fun homeSnapshotFile() = File(filesDir, "home_snapshot.json")

    private fun saveHomeSnapshot(dramas: List<NetClient.Drama>) {
        if (dramas.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            try {
                val arr = org.json.JSONArray()
                dramas.take(40).forEach { d ->
                    arr.put(org.json.JSONObject()
                        .put("id", d.id).put("t", d.title).put("c", d.cover))
                }
                homeSnapshotFile().writeText(arr.toString())
            } catch (e: Throwable) {
                AppLog.d("MainActivity", "首屏快照写入失败: " + (e.message ?: ""))
            }
        }
    }

    private fun renderHomeSnapshot() {
        try {
            val f = homeSnapshotFile()
            if (!f.exists() || f.length() < 16) return
            val arr = org.json.JSONArray(f.readText())
            val list = ArrayList<NetClient.Drama>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.optString("id")
                if (id.isEmpty()) continue
                list.add(NetClient.Drama.minimal(id, o.optString("t"), o.optString("c")))
            }
            if (list.isEmpty()) {
                // 字段缺失/条数为 0：静默丢弃快照，走原网络路径
                AppLog.d("MainActivity", "首页快照失效，走网络")
                return
            }
            AppLog.d("MainActivity", "首页快照命中/" + list.size + " 条（catalog 返回前先出画）")
            adapter.submitCatalog(list)
            adapter.setHero(list.first())
            focusHeroPlay()
        } catch (e: Throwable) {
            // 读失败/解析失败：不允许因为快照把首页搞白，静默退回原网络路径
            AppLog.d("MainActivity", "首页快照失效，走网络: " + (e.message ?: ""))
        }
    }

    private fun loadPage(reset: Boolean) {
        if (loading) return
        if (!recEnabled(SettingsActivity.REC_NEW)) return
        loading = true
        val offset = if (reset) 0 else nextOffset
        val session = if (reset) "" else sessionId

        progress.visibility = View.VISIBLE
        statusText.visibility = View.GONE

        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    // reset 首页优先收 onCreate 里抢跑的结果（省掉被 inflate 挡住的 150~220ms）
                    val gate = if (reset) earlyCatalog else null
                    earlyCatalog = null
                    gate?.await() ?: run {
                        // 首页「新上架」固定用真人剧最新流（原型同款数据源）
                        App.netClient.catalog("short_play", "default", offset, session)
                    }
                }
                if (reset) {
                    adapter.submitCatalog(result.dramas)
                    adapter.setHero(result.dramas.firstOrNull())
                    recycler.scrollToPosition(0)
                    focusHeroPlay()
                    saveHomeSnapshot(result.dramas)
                } else {
                    adapter.appendCatalog(result.dramas)
                }
                nextOffset = result.nextOffset
                sessionId = result.sessionId
                hasMore = result.hasMore
                if (adapter.currentCatalog().isEmpty()) {
                    statusText.text = getString(R.string.empty)
                    statusText.visibility = View.VISIBLE
                }
            } catch (e: Exception) {
                if (adapter.currentCatalog().isEmpty()) {
                    statusText.text = getString(R.string.load_failed)
                    statusText.visibility = View.VISIBLE
                }
            } finally {
                progress.visibility = View.GONE
                loading = false
            }
        }
    }

    /** 今日热播：用热播榜第一页前 5 名；失败静默，不挡首页主体 */
    private fun loadHot() {
        if (hotRequested) return
        if (!recEnabled(SettingsActivity.REC_HOT)) return
        hotRequested = true
        scope.launch {
            try {
                val page = withContext(Dispatchers.IO) {
                    App.netClient.ranking(NetClient.RANK_BOARDS[0], 1)
                }
                adapter.setHot(page.items.take(5))
            } catch (e: Exception) {
                // 忽略：热播区块缺位可接受
            }
        }
    }

    private fun toggleFavorite(drama: NetClient.Drama) {
        val on = App.watchHistory.toggleFavorite(drama.id, drama.title, drama.cover)
        Toast.makeText(
            this,
            getString(if (on) R.string.favorite_added else R.string.favorite_removed),
            Toast.LENGTH_SHORT
        ).show()
        adapter.refreshHeroFavorite()
    }

    private fun openDetail(drama: NetClient.Drama) {
        startActivity(
            Intent(this, DetailActivity::class.java)
                .putExtra(DetailActivity.EXTRA_SERIES_ID, drama.id)
                .putExtra(DetailActivity.EXTRA_TITLE, drama.title)
                .putExtra(DetailActivity.EXTRA_COVER, drama.cover)
        )
    }

    /** Hero 到位后把首焦点交给「立即播放」（TV 遥控直达主行动） */
    private fun focusHeroPlay() {
        if (heroFocused) return
        heroFocused = true
        recycler.post {
            val vh = recycler.findViewHolderForAdapterPosition(0) as? HomeAdapter.HeroVH
            vh?.itemView?.findViewById<View>(R.id.hero_play)?.requestFocus()
        }
    }

    override fun onResume() {
        super.onResume()
        UiScale.applyImmersive(this)
        // 设置页改了字体/封面大小/UI 形态：都必须重建 Activity 才生效（字号走
        // attachBaseContext 的 Configuration，形态影响整套布局与边距），直接重建本页。
        val font = UiScale.userFontBoost(this)
        val cover = UiScale.userCoverScale(this)
        val mode = UiScale.uiMode(this)
        if (font != fontScaleApplied || cover != coverScaleApplied || mode != uiModeApplied) {
            fontScaleApplied = font
            coverScaleApplied = cover
            uiModeApplied = mode
            recreate()
            return
        }
        // 时钟：回到前台立刻对齐一次，再交回每分钟自调度
        clockHandler.removeCallbacks(clockTick)
        clockTick.run()
        // 详情页可能改了进度/收藏，设置页可能改了推荐开关，回来统一刷新
        applyRecPreferences()
    }

    override fun onPause() {
        // 离开首页就停表，避免后台空转
        clockHandler.removeCallbacks(clockTick)
        super.onPause()
    }

    /* ==================== 内容推荐开关 ==================== */

    private fun uiPrefs() = getSharedPreferences(SettingsActivity.UI_PREFS, MODE_PRIVATE)

    private fun recEnabled(key: String) = uiPrefs().getBoolean(key, true)

    /**
     * 设置页「内容推荐」三个开关回到前台时生效：
     * 继续观看只看历史；热播/新上架关掉就清空且不再请求，重新打开补一次。
     */
    private fun applyRecPreferences() {
        adapter.setContinue(
            if (recEnabled(SettingsActivity.REC_CONTINUE)) {
                App.watchHistory.list().take(continueCount())
            } else {
                emptyList()
            }
        )

        if (!recEnabled(SettingsActivity.REC_HOT)) {
            adapter.setHot(emptyList())
            hotRequested = false
        } else if (!hotRequested) {
            loadHot()
        }

        if (!recEnabled(SettingsActivity.REC_NEW)) {
            if (adapter.currentCatalog().isNotEmpty()) {
                adapter.submitCatalog(emptyList())
                adapter.setHero(null)
                nextOffset = 0
                sessionId = ""
                hasMore = false
                statusText.visibility = View.GONE
            }
        } else if (adapter.currentCatalog().isEmpty() && !loading) {
            loadPage(true)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /**
     * 首页返回键：列表已往下翻过时先滚回顶部（顶部有搜索入口），
     * 已在顶部时再按才弹退出确认，避免误触直接退出。
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            val lm = recycler.layoutManager as? GridLayoutManager
            if (lm != null && lm.findFirstVisibleItemPosition() > 0) {
                recycler.scrollToPosition(0)
                return true
            }
            showExitConfirm()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun showExitConfirm() {
        val dialog = AlertDialog.Builder(this)
            .setTitle("退出")
            .setMessage("确定退出红果TV吗？")
            .setPositiveButton("退出") { _, _ -> finish() }
            .setNegativeButton("取消", null)
            .setCancelable(true)
            .create()
        // 遥控器：弹窗默认没有按钮焦点，首次按 OK 没反应。默认聚焦「取消」，
        // 既让 OK/确定键立即可用，也避免误触直接退出。
        dialog.setOnShowListener {
            // post 到下一帧，避免对话框尚未完成布局时 requestFocus 无效
            dialog.window?.decorView?.post {
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
            }
        }
        dialog.show()
    }

    /** 首页「继续观看」展示的剧集数（设置页可配，默认 3，上限 20）。 */
    private fun continueCount(): Int =
        getSharedPreferences(SettingsActivity.UI_PREFS, MODE_PRIVATE)
            .getInt(SettingsActivity.CONTINUE_COUNT, 3)
            .coerceIn(1, 20)
}
