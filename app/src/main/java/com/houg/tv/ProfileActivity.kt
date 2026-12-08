package com.houg.tv

import android.content.Intent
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 我的（个人中心）：展示扫码登录的账号与云端观看历史。
 *
 * 数据来源：passport/account/info/v2（账号）+ read_progress/recent/v（云历史），
 * 都要求已扫码登录且带上全套 cookie。
 */
class ProfileActivity : AppCompatActivity() {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    /** series_id → 卡片缓存（本次进程内有效，重复进入秒开）。 */
    private val cache = HashMap<String, NetClient.Drama>()
    private lateinit var adapter: DramaAdapter
    private lateinit var empty: TextView
    private var tab = TAB_HISTORY

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_profile)
        UiScale.applyImmersive(this)

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        empty = findViewById<TextView>(R.id.empty)
        val recycler = findViewById<RecyclerView>(R.id.recycler)
        adapter = DramaAdapter { d -> openDetail(d) }
        recycler.layoutManager = GridLayoutManager(this, 3)
        recycler.adapter = adapter

        findViewById<View>(R.id.btn_login_state).setOnClickListener {
            if (SessionStore.loggedIn(this)) {
                SessionStore.clear(this)
                findViewById<TextView>(R.id.name).text = "未登录"
                findViewById<TextView>(R.id.sub).text = "登录后可同步云端观看历史"
                findViewById<TextView>(R.id.btn_login_state).text = "扫码登录"
                findViewById<ImageView>(R.id.avatar).setImageDrawable(null)
                adapter.submit(emptyList())
                empty.visibility = View.VISIBLE
                empty.text = "未登录，点右上角扫码登录"
            } else {
                startActivity(Intent(this, QrLoginActivity::class.java))
            }
        }

        findViewById<View>(R.id.tab_history).setOnClickListener { switchTab(TAB_HISTORY) }
        findViewById<View>(R.id.tab_favorite).setOnClickListener { switchTab(TAB_FAVORITE) }

        load()
    }

    override fun onResume() {
        super.onResume()
        // 从登录页返回后刷新
        if (SessionStore.loggedIn(this)) load()
    }

    private fun switchTab(t: Int) {
        tab = t
        findViewById<TextView>(R.id.tab_history).setTextColor(
            if (t == TAB_HISTORY) getColor(R.color.text_primary) else getColor(R.color.text_secondary))
        findViewById<TextView>(R.id.tab_favorite).setTextColor(
            if (t == TAB_FAVORITE) getColor(R.color.text_primary) else getColor(R.color.text_secondary))
        load()
    }

    private fun load() {
        val loggedIn = SessionStore.loggedIn(this)
        findViewById<TextView>(R.id.btn_login_state).text = if (loggedIn) "退出登录" else "扫码登录"
        if (!loggedIn) {
            empty.visibility = View.VISIBLE
            empty.text = "未登录，点右上角扫码登录"
            adapter.submit(emptyList())
            return
        }
        scope.launch {
            try {
                if (tab == TAB_HISTORY) {
                    val info = withContext(Dispatchers.IO) { App.netClient.fetchAccountInfo() }
                    findViewById<TextView>(R.id.name).text =
                        info.name.ifEmpty { "已登录" }
                    findViewById<TextView>(R.id.sub).text = "已同步云端历史"
                    if (info.avatarUrl.isNotEmpty()) {
                        Glide.with(this@ProfileActivity)
                            .load(info.avatarUrl)
                            .circleCrop()
                            .into(findViewById(R.id.avatar))
                    }
                    AppLog.d("Profile", "账号 " + info.name)
                }
                val dramas = withContext(Dispatchers.IO) { loadDramas() }
                adapter.submit(dramas)
                empty.visibility = if (dramas.isEmpty()) View.VISIBLE else View.GONE
                empty.text = if (dramas.isEmpty()) "暂无记录" else ""
            } catch (e: Exception) {
                AppLog.d("Profile", "加载失败: " + e.message)
                empty.visibility = View.VISIBLE
                empty.text = "加载失败：" + (e.message ?: "")
            }
        }
    }

    /** 云历史 → 剧卡片：并发拉详情，带内存缓存，避免 10 次串行等待。 */
    private suspend fun loadDramas(): List<NetClient.Drama> {
        if (tab == TAB_FAVORITE) {
            // 已登录用云端收藏，未登录退回本地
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
        val t0 = System.currentTimeMillis()
        val list = App.netClient.fetchCloudHistory(12)
        // 缓存命中直接用，未命中的并发拉
        val cached = list.map { cache[it.seriesId] }
        val result = coroutineScope {
            list.mapIndexed { i, item ->
                async(Dispatchers.IO) {
                    val hit = cached[i]
                    if (hit != null) {
                        val idx = 0
                        NetClient.Drama.minimalWithRemark(
                            hit.id, hit.title, hit.cover, remarkOf(item, hit.id))
                    } else {
                        try {
                            val page = App.netClient.detail(item.seriesId)
                            val remark = remarkOf(item, item.seriesId, page)
                            val d = NetClient.Drama.minimalWithRemark(
                                item.seriesId, page.title, page.cover, remark)
                            cache[item.seriesId] = d
                            d
                        } catch (e: Exception) {
                            AppLog.d("Profile", "详情失败 " + item.seriesId + ": " + e.message)
                            null
                        }
                    }
                }
            }.awaitAll().filterNotNull()
        }
        AppLog.d("Profile", "云历史 " + result.size + " 条，耗时 " +
                (System.currentTimeMillis() - t0) + "ms")
        return result
    }

    /** 用当前集 vid 反查集号。 */
    private fun remarkOf(item: NetClient.CloudHistoryItem, seriesId: String,
                         page: NetClient.SeriesDetail? = null): String {
        val idx = page?.episodes?.firstOrNull { it.vid == item.itemId }?.index ?: 0
        return if (idx > 0) "看到第 $idx 集" else ""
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
