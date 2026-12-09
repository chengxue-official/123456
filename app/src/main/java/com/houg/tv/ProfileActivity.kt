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
    private var filter = FILTER_ALL
    private val allDramas = ArrayList<NetClient.Drama>()
    /** 已看完判定：最后一集且播放进度接近片尾。 */
    private val finishedIds = HashSet<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_profile)
        UiScale.applyImmersive(this)

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        empty = findViewById(R.id.empty)
        recycler = findViewById(R.id.recycler)
        adapter = DramaAdapter { d -> openDetail(d) }
        recycler.layoutManager = GridLayoutManager(this, 3)
        recycler.adapter = adapter

        findViewById<View>(R.id.tab_history).setOnClickListener { switchTab(TAB_HISTORY) }
        findViewById<View>(R.id.tab_favorite).setOnClickListener { switchTab(TAB_FAVORITE) }

        findViewById<View>(R.id.filter_all).setOnClickListener { switchFilter(FILTER_ALL) }
        findViewById<View>(R.id.filter_unfinished).setOnClickListener { switchFilter(FILTER_UNFINISHED) }
        findViewById<View>(R.id.filter_finished).setOnClickListener { switchFilter(FILTER_FINISHED) }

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
    }

    override fun onResume() {
        super.onResume()
        if (SessionStore.loggedIn(this)) load()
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

    private fun switchFilter(f: Int) {
        filter = f
        paintChip(R.id.filter_all, f == FILTER_ALL)
        paintChip(R.id.filter_unfinished, f == FILTER_UNFINISHED)
        paintChip(R.id.filter_finished, f == FILTER_FINISHED)
        applyFilter()
    }

    private fun applyFilter() {
        val list = when (filter) {
            FILTER_FINISHED -> allDramas.filter { finishedIds.contains(it.id) }
            FILTER_UNFINISHED -> allDramas.filter { !finishedIds.contains(it.id) }
            else -> allDramas
        }
        adapter.submit(list)
        empty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        if (list.isEmpty()) empty.text = "暂无记录"
    }

    private fun clearUi() {
        findViewById<TextView>(R.id.name).text = "未登录"
        findViewById<TextView>(R.id.btn_login_state).text = "扫码登录"
        findViewById<ImageView>(R.id.avatar).setImageDrawable(null)
        allDramas.clear()
        finishedIds.clear()
        adapter.submit(emptyList())
        empty.visibility = View.VISIBLE
        empty.text = "未登录，点右上角扫码登录"
    }

    private fun load() {
        val loggedIn = SessionStore.loggedIn(this)
        findViewById<TextView>(R.id.btn_login_state).text =
            if (loggedIn) "退出登录" else "扫码登录"
        if (!loggedIn) {
            clearUi()
            return
        }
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
        finishedIds.clear()
        val out = list.map { it ->
            val remark = buildString {
                if (it.episodeIndex > 0) append("第").append(it.episodeIndex).append("集")
                if (it.episodeCount > 0) {
                    if (isNotEmpty()) append("/")
                    append(it.episodeCount).append("集")
                }
                if (it.episodeIndex <= 0 && it.episodeCount <= 0) append("")
            }
            // 已看完：最后一集且进度接近片尾（>95%）
            if (it.episodeCount > 0 && it.episodeIndex >= it.episodeCount &&
                it.durationMs > 0 && it.playPositionMs * 100 / it.durationMs >= 95) {
                finishedIds.add(it.seriesId)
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

        private const val FILTER_ALL = 0
        private const val FILTER_UNFINISHED = 1
        private const val FILTER_FINISHED = 2
    }
}
