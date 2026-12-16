package com.houg.tv

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.houg.tv.net.NetClient
import com.houg.tv.net.SessionStore
import com.houg.tv.util.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 我的（个人中心）：账号 + 历史/收藏/点赞/预约 + 全部/未看完/已看完 筛选。
 *
 * 历史走 read_history/list/v?book_type=2（缺 book_type 恒空），返回体已含
 * 剧名/封面/集号/总集数，无需再查详情；分页为 count+offset，next_offset 给起点。
 */
class ProfileActivity : AppCompatActivity() {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val cache = HashMap<String, NetClient.Drama>()
    private lateinit var adapter: DramaAdapter
    private lateinit var empty: TextView
    private lateinit var recycler: RecyclerView

    private var tab = TAB_HISTORY
    private val allDramas = ArrayList<NetClient.Drama>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_profile)
        UiScale.applyImmersive(this)

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<View>(R.id.btn_center_login).setOnClickListener {
            startActivity(Intent(this, QrLoginActivity::class.java))
        }
        empty = findViewById(R.id.empty)
        recycler = findViewById(R.id.recycler)
        adapter = DramaAdapter { d -> openDetail(d) }
        recycler.layoutManager = GridLayoutManager(this, 6)
        recycler.adapter = adapter
        recycler.addItemDecoration(GridSpacingDecoration(UiScale.gapPx(this)))
        // 电视横屏放 6 列，手机竖屏自动收窄（与首页同一套 gridPlan）
        recycler.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            recycler.post { recomputeSpan() }
        }
        recycler.post { recomputeSpan() }

        findViewById<View>(R.id.tab_history).setOnClickListener { switchTab(TAB_HISTORY) }
        findViewById<View>(R.id.tab_favorite).setOnClickListener { switchTab(TAB_FAVORITE) }


        findViewById<View>(R.id.btn_refresh).setOnClickListener {
            cache.clear()
            load()
        }
        findViewById<View>(R.id.btn_login_state).setOnClickListener {
            if (SessionStore.loggedIn(this)) {
                SessionStore.clear(this)
                clearUi()
            } else {
                startActivity(Intent(this, QrLoginActivity::class.java))
            }
        }

        switchTab(TAB_HISTORY)
        // 进页面先把焦点给「历史」标签，遥控器才有起点
        findViewById<View>(R.id.tab_history).requestFocus()
    }

    override fun onResume() {
        super.onResume()
        if (SessionStore.loggedIn(this)) load()
    }

    /** 按可用宽度算列数：电视横屏 6 列，手机竖屏约 3 列。 */
    private fun recomputeSpan() {
        val avail = recycler.width - recycler.paddingLeft - recycler.paddingRight
        if (avail <= 0) return
        val gapPx = UiScale.gapPx(this)
        val targetPx = (UiScale.coverWidthDp(this) * resources.displayMetrics.density).toInt()
        val plan = gridPlan(avail, gapPx, targetPx, 2, 12)
        val lm = recycler.layoutManager as? GridLayoutManager
        if (lm == null || lm.spanCount != plan.columns) {
            recycler.layoutManager = GridLayoutManager(this, plan.columns)
        }
    }

    private fun toast(s: String) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun paintChip(id: Int, on: Boolean) {
        findViewById<TextView>(id).apply {
            isSelected = on
            setTextColor(if (on) getColor(R.color.text_primary) else getColor(R.color.text_secondary))
        }
    }

    private fun switchTab(t: Int) {
        tab = t
        paintChip(R.id.tab_history, t == TAB_HISTORY)
        paintChip(R.id.tab_favorite, t == TAB_FAVORITE)
        load()
    }

    private fun applyFilter() {
        adapter.submit(allDramas)
        empty.visibility = if (allDramas.isEmpty()) View.VISIBLE else View.GONE
        if (allDramas.isEmpty()) empty.text = "暂无记录"
    }

    /** 未登录：只显示居中的大按钮；已登录：显示列表。 */
    private fun showLoginPanel(show: Boolean) {
        findViewById<View>(R.id.login_panel).visibility = if (show) View.VISIBLE else View.GONE
        recycler.visibility = if (show) View.GONE else View.VISIBLE
        empty.visibility = View.GONE
        // 未登录时标签与刷新都没意义，一并隐藏，只留中间的大按钮
        val gone = if (show) View.GONE else View.VISIBLE
        findViewById<View>(R.id.tab_history).visibility = gone
        findViewById<View>(R.id.tab_favorite).visibility = gone
        findViewById<View>(R.id.btn_refresh).visibility = gone
        if (show) {
            // 布局完成后再请求焦点，否则会落在「返回」上
            findViewById<View>(R.id.btn_center_login).post {
                findViewById<View>(R.id.btn_center_login).requestFocus()
            }
        }
    }

    private fun clearUi() {
        findViewById<TextView>(R.id.name).text = "未登录"
        findViewById<TextView>(R.id.btn_login_state).visibility = View.GONE
        findViewById<ImageView>(R.id.avatar).setImageDrawable(null)
        allDramas.clear()
        adapter.submit(emptyList())
        showLoginPanel(true)
    }

    private fun load() {
        val loggedIn = SessionStore.loggedIn(this)
        findViewById<TextView>(R.id.btn_login_state).text = "退出登录"
        findViewById<View>(R.id.btn_login_state).visibility =
            if (loggedIn) View.VISIBLE else View.GONE
        if (!loggedIn) {
            clearUi()
            return
        }
        showLoginPanel(false)
        scope.launch {
            try {
                if (tab == TAB_HISTORY) {
                    runCatching {
                        val info = withContext(Dispatchers.IO) { App.netClient.fetchAccountInfo() }
                        findViewById<TextView>(R.id.name).text = info.name.ifEmpty { "已登录" }
                        if (info.avatarUrl.isNotEmpty()) {
                            Glide.with(this@ProfileActivity)
                                .load(info.avatarUrl).circleCrop()
                                .into(findViewById(R.id.avatar))
                        }
                    }
                }
                val dramas = withContext(Dispatchers.IO) { loadDramas() }
                allDramas.clear()
                allDramas.addAll(dramas)
                applyFilter()
            } catch (e: Exception) {
                AppLog.d("Profile", "加载失败: " + e.message)
                empty.visibility = View.VISIBLE
                empty.text = "加载失败：" + (e.message ?: "")
            }
        }
    }

    private suspend fun loadDramas(): List<NetClient.Drama> {
        if (tab == TAB_FAVORITE) {
            if (SessionStore.loggedIn(this)) {
                runCatching {
                    val favs = App.netClient.fetchCloudFavorites(50)
                    if (favs.isNotEmpty()) {
                        return coroutineScope {
                            favs.map { f ->
                                async(Dispatchers.IO) {
                                    cache[f.seriesId] ?: try {
                                        val page = App.netClient.detail(f.seriesId)
                                        val d = NetClient.Drama.minimal(
                                            f.seriesId, page.title, page.cover)
                                        cache[f.seriesId] = d
                                        d
                                    } catch (e: Exception) {
                                        null
                                    }
                                }
                            }.awaitAll().filterNotNull()
                        }
                    }
                }
            }
            return App.watchHistory.favorites().map {
                NetClient.Drama.minimal(it.seriesId, it.title, it.cover)
            }
        }
        if (tab != TAB_HISTORY) return emptyList()

        val t0 = System.currentTimeMillis()
        val list = App.netClient.fetchCloudHistory(200, 0)
        val out = list.map { it ->
            val remark = buildString {
                if (it.episodeIndex > 0) append("第").append(it.episodeIndex).append("集")
                if (it.episodeCount > 0) {
                    if (isNotEmpty()) append("/")
                    append(it.episodeCount).append("集")
                }
                if (it.episodeIndex <= 0 && it.episodeCount <= 0) append("")
            }
            val d = NetClient.Drama.minimalWithRemark(it.seriesId, it.title, it.cover, remark)
            cache[it.seriesId] = d
            d
        }
        AppLog.d("Profile", "云历史 " + out.size + " 条，耗时 " + (System.currentTimeMillis() - t0) + "ms")
        return out
    }

    private fun openDetail(d: NetClient.Drama) {
        startActivity(Intent(this, DetailActivity::class.java)
            .putExtra(DetailActivity.EXTRA_SERIES_ID, d.id))
    }

    override fun onDestroy() {
        super.onDestroy()
    }

    companion object {
        private const val TAB_HISTORY = 0
        private const val TAB_FAVORITE = 1

    }
}
