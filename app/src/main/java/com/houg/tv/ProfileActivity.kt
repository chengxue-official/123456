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

    /** 云历史 → 剧卡片：拿 series_id 拉详情补标题封面。 */
    private fun loadDramas(): List<NetClient.Drama> {
        val out = ArrayList<NetClient.Drama>()
        if (tab == TAB_HISTORY) {
            val list = App.netClient.fetchCloudHistory(12)
            for (it in list) {
                try {
                    val page = App.netClient.detail(it.seriesId)
                    // 用当前集 vid 反查集号，副标题显示「看到第 N 集」
                    val idx = page.episodes.firstOrNull { ep -> ep.vid == it.itemId }?.index ?: 0
                    val remark = if (idx > 0) "看到第 " + idx + " 集" else ""
                    out.add(NetClient.Drama.minimalWithRemark(
                        it.seriesId, page.title, page.cover, remark))
                } catch (e: Exception) {
                    AppLog.d("Profile", "详情失败 " + it.seriesId + ": " + e.message)
                }
            }
        } else {
            for (e in App.watchHistory.favorites()) {
                out.add(NetClient.Drama.minimal(e.seriesId, e.title, e.cover))
            }
        }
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
