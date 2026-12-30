package com.houg.tv

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.houg.tv.net.NetClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 详情页：封面 + 简介 + 收藏按钮 + 选集（带续播定位） */
class DetailActivity : AppCompatActivity() {

    /** 全局 density/字号缩放（1280×720dp 设计画布），见 UiScale.warp */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(UiScale.warp(newBase))
    }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private lateinit var seriesId: String
    private lateinit var seriesTitle: String
    private lateinit var seriesCover: String

    private var episodes: List<NetClient.Episode> = emptyList()
    private var lastEp = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UiScale.applyImmersive(this)
        // 布局按设备形态选：TV 横排（左封面右选集）/ 手机竖排（海报卡 + 下方选集）。
        // 不用 layout-port：manifest 是 landscape 且 configChanges 声明了 orientation，
        // 旋转不重建 Activity，orientation 限定符不可靠。
        setContentView(
            if (UiScale.isTv(this)) R.layout.activity_detail
            else R.layout.activity_detail_phone
        )
        // 手机触摸端：按钮降级为普通可点击，避免第一次点击只聚焦
        UiScale.softenTouchFocus(findViewById(android.R.id.content))
        // 手机端触控目标：32–44dp 按钮/胶囊抬到 48dp（TV 不生效）
        UiScale.enforceTouchTargets(findViewById(android.R.id.content))

        seriesId = intent.getStringExtra(EXTRA_SERIES_ID) ?: ""
        seriesTitle = intent.getStringExtra(EXTRA_TITLE) ?: ""
        seriesCover = intent.getStringExtra(EXTRA_COVER) ?: ""

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }

        // 选集网格：列数/格宽自适应（TV 100dp / 手机 88dp 目标宽），与剧集卡片同一套算法
        installAutoGrid(findViewById(R.id.episode_recycler), UiScale.episodeWidthDp(this), 4, 12)

        val titleView = findViewById<TextView>(R.id.detail_title)
        titleView.text = seriesTitle

        val cover = findViewById<ImageView>(R.id.detail_cover)
        if (seriesCover.isNotEmpty()) {
            Glide.with(this).load(seriesCover)
                .placeholder(android.R.color.darker_gray)
                .error(android.R.color.darker_gray)
                .into(cover)
        }
        // 播放入口：本页原先只有「第 N 集」文本，点封面/按旧坐标点全部落空（该区域无监听，
        // 不导航、不报错、不打日志），见 docs/qa/32bit/playnav-repro.md。
        // 现在封面整块可点 + 标题区右下明确的「立即播放」按钮，两者同一行为：
        // 有观看进度 → 续播上次那集；无进度 → 第 1 集。
        cover.setOnClickListener { playPrimary() }
        findViewById<View>(R.id.detail_play)?.let { btn ->
            btn.setOnClickListener { playPrimary() }
            // 首帧就有焦点锚点：选集数据回来之前，遥控按 OK 也能看到落点
            btn.post { btn.requestFocus() }
        }
        // 空/失败态的重试入口：重新拉取详情（与进页同一路径，状态在 loadDetail 里重置）
        findViewById<View>(R.id.btn_retry)?.setOnClickListener { loadDetail() }

        updateFavoriteButton()
        findViewById<View>(R.id.btn_favorite).setOnClickListener { toggleFavorite() }

        loadDetail()
    }

    private fun toggleFavorite() {
        val now = App.watchHistory.toggleFavorite(seriesId, seriesTitle, seriesCover)
        updateFavoriteButton()
        Toast.makeText(
            this,
            if (now) R.string.favorite_added else R.string.favorite_removed,
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun updateFavoriteButton() {
        val btn = findViewById<TextView>(R.id.btn_favorite)
        val fav = seriesId.isNotEmpty() && App.watchHistory.isFavorite(seriesId)
        btn.text = if (fav) getString(R.string.favorited) else getString(R.string.favorite)
        btn.isSelected = fav
    }

    private fun loadDetail() {
        val progress = findViewById<View>(R.id.progress)
        val statusBox = findViewById<View>(R.id.episode_status)
        val statusText = findViewById<TextView>(R.id.status_text)
        val retryBtn = findViewById<View>(R.id.btn_retry)
        val playBtn = findViewById<View>(R.id.detail_play)
        // 重试重入：上一轮空/失败时播放入口被收起，这里先放回来（再失败会重新收起）。
        // 顺序不能反：先把 detail_play 变 VISIBLE，再把焦点从即将隐藏的「重试」挪走 ——
        // 否则 GONE 触发 clearFocus()，焦点原地消失（与 F2 同一机制）。
        playBtn?.visibility = View.VISIBLE
        if (retryBtn?.hasFocus() == true) playBtn?.requestFocus()
        progress.visibility = View.VISIBLE
        statusBox?.visibility = View.GONE
        statusText.visibility = View.GONE
        retryBtn?.visibility = View.GONE

        scope.launch {
            try {
                val detail = withContext(Dispatchers.IO) {
                    App.netClient.detail(seriesId)
                }
                episodes = detail.episodes
                val titleView = findViewById<TextView>(R.id.detail_title)
                titleView.text = detail.title
                // 详情接口拿到的标题/封面比列表页更准，回填给收藏与历史用
                if (detail.title.isNotEmpty()) seriesTitle = detail.title
                if (detail.cover.isNotEmpty()) seriesCover = detail.cover
                val meta = findViewById<TextView>(R.id.detail_meta)
                val countText = getString(R.string.episode_count, episodes.size.toString())
                meta.text = countText
                val intro = findViewById<TextView>(R.id.detail_intro)
                intro.text = detail.intro
                if (detail.cover.isNotEmpty()) {
                    Glide.with(this@DetailActivity).load(detail.cover)
                        .placeholder(android.R.color.darker_gray)
                        .error(android.R.color.darker_gray)
                        .into(findViewById(R.id.detail_cover))
                }

                lastEp = App.watchHistory.lastEpisode(seriesId)
                // 首播加速：停留在详情页的这几秒里，后台把首集（和续播集）的取流预热好。
                // 起播慢的大头是播放接口的「200 空 body 墙」（约 14s），提前做掉后
                // 播放器起播只剩 fallback 一跳 + 下载重封装。
                prewarmPlayModels()
                // 详情接口拿到的标题/封面更权威，若已收藏则**原地**刷新收藏项元数据
                // （不动收藏时间，避免"只是看了下详情"就把该剧顶到收藏列表最前）
                App.watchHistory.updateFavoriteMeta(seriesId, seriesTitle, seriesCover)

                // 续播入口：有历史进度时在选集上方显示「继续观看 第N集」
                val resumeBtn = findViewById<TextView>(R.id.btn_resume)
                if (lastEp > 0 && episodes.isNotEmpty()) {
                    resumeBtn.text = getString(R.string.continue_ep, lastEp.toString())
                    resumeBtn.visibility = View.VISIBLE
                    resumeBtn.setOnClickListener { resumePlay() }
                } else {
                    resumeBtn.visibility = View.GONE
                }

                // 同系列其他季 + 相关推荐：后台取数，命中才展示，不挡首屏
                loadCompanions(detail.title, seriesId)

                val episodeAdapter = EpisodeAdapter(episodes, lastEp) { ep -> playEpisode(ep) }
                val recycler = findViewById<RecyclerView>(R.id.episode_recycler)
                recycler.adapter = episodeAdapter
                // 焦点：优先落在「继续观看」，否则落在上次看的集，最后才落第 1 集
                recycler.post {
                    val playBtn = findViewById<View>(R.id.detail_play)
                    // F1：只有列表确实有集时才挂显式 ↓ 死链。空/未就绪时保持 NO_ID，
                    // 交回 FocusFinder 的几何搜索 —— FocusFinder 命中显式 id 就直接返回、
                    // 不做几何回退，RV 无子项时 requestFocus 失败 ⇒ 按键被吃掉（死键）。
                    playBtn?.nextFocusDownId =
                        if (episodes.isNotEmpty()) R.id.episode_recycler else View.NO_ID
                    when {
                        // 有续播：焦点落到「继续观看 第 N 集」（与主播放入口同一行为）
                        lastEp > 0 && resumeBtn.visibility == View.VISIBLE -> resumeBtn.requestFocus()
                        // 否则默认焦点落在「立即播放」：遥控按 OK 即播，位置首帧即终值
                        playBtn != null && playBtn.visibility == View.VISIBLE -> playBtn.requestFocus()
                        else -> {
                            // F3：episode_recycler 自身不可聚焦，原来的 recycler.requestFocus()
                            // 恒返回 false（假兜底）。空/失败态焦点交「重试」，有集才交集格，
                            // 实在没有才回落「返回」。
                            val retry = findViewById<View>(R.id.btn_retry)
                            val idx = episodes.indexOfFirst { it.index == lastEp }.coerceAtLeast(0)
                            val holder = if (episodes.isEmpty()) null
                                else recycler.findViewHolderForAdapterPosition(idx)
                            when {
                                retry?.visibility == View.VISIBLE -> retry.requestFocus()
                                holder != null -> holder.itemView.requestFocus()
                                else -> findViewById<View>(R.id.btn_back)?.requestFocus()
                            }
                        }
                    }
                }
                updateFavoriteButton()

                if (episodes.isEmpty()) {
                    // 空/失败态：文案 + 可聚焦「重试」（F3）
                    showEpisodeStatus(
                        if (detail.title == seriesId) {
                            // 服务端没这个条目（已下架/无效 ID）：App 版与网页版都拿不到
                            // 标题，回退为传入的 seriesId
                            "该内容可能已下架或暂时无法观看"
                        } else {
                            getString(R.string.empty)
                        }
                    )
                    // F2：置 GONE 前先转移焦点（GONE 会 clearFocus），再收起播放入口
                    hidePrimaryPlay()
                    // F3：空态焦点显式给「重试」
                    findViewById<View>(R.id.btn_retry)?.requestFocus()
                }
            } catch (e: Exception) {
                // 「已下架」类业务异常直接显示；网络类异常显示通用重试文案
                val msg = e.message ?: ""
                showEpisodeStatus(if (msg.contains("下架")) msg else getString(R.string.load_failed))
                // F2：catch 分支同样在置 GONE 前转移焦点
                hidePrimaryPlay()
                findViewById<View>(R.id.btn_retry)?.requestFocus()
            } finally {
                progress.visibility = View.GONE
            }
        }
    }

    /** 空/失败态：显示文案 + 可聚焦的「重试」按钮（重试重走 loadDetail）。 */
    private fun showEpisodeStatus(text: String) {
        val statusText = findViewById<TextView>(R.id.status_text)
        statusText.text = text
        statusText.visibility = View.VISIBLE
        findViewById<View>(R.id.btn_retry)?.visibility = View.VISIBLE
        findViewById<View>(R.id.episode_status)?.visibility = View.VISIBLE
    }

    /**
     * 收起「立即播放」入口。
     *
     * View.java:18586：GONE 时会 `if (hasFocus()) clearFocus()`。只改 visibility 不转移焦点，
     * 结果是整页没有焦点视图，用户看到「焦点凭空消失」，下一次方向键才经
     * ViewRootImpl.restoreDefaultFocus() 落回「返回」（详情页 F2）。
     * 触发条件：`detail_play` 自己有焦点，或焦点还留在同一个封面区块里
     * （`detail_cover` 因 clickable 自动可聚焦，也属于该区块）。
     * 兜底：`btn_back` 不存在时退回页面根节点的 FOCUS_DOWN 搜索 = 第一个可聚焦控件。
     */
    private fun hidePrimaryPlay() {
        val playBtn = findViewById<View>(R.id.detail_play) ?: return
        val focused = currentFocus
        val inCoverBlock = focused === playBtn ||
            (focused != null && focused.parent === playBtn.parent)
        playBtn.visibility = View.GONE
        if (!inCoverBlock) return
        val back = findViewById<View>(R.id.btn_back)
        if (back != null && back.requestFocus()) return
        findViewById<View>(android.R.id.content)?.requestFocus(View.FOCUS_DOWN)
    }

    /**
     * 「同系列剧集」+「相关推荐」两个区块：放 IO 线程取数，失败静默——
     * 联动是锦上添花，不能影响详情页可用性。
     */
    private fun loadCompanions(title: String, selfId: String) {
        // 无季标记的片名也查：查不到兄弟季就整块隐藏
        scope.launch {
            val list = withContext(Dispatchers.IO) {
                try {
                    App.netClient.findSiblingSeasons(title, selfId)
                } catch (e: Exception) {
                    emptyList<NetClient.Drama>()
                }
            }
            fillCardRow(R.id.season_section, R.id.season_row, list)
        }
        scope.launch {
            val list = withContext(Dispatchers.IO) {
                try {
                    App.netClient.findRelated(title, selfId)
                } catch (e: Exception) {
                    emptyList<NetClient.Drama>()
                }
            }
            fillCardRow(R.id.related_section, R.id.related_row, list)
        }
    }

    /** 把剧集列表填进横滑卡片行（item_season 小卡），空列表时整块隐藏。 */
    private fun fillCardRow(sectionId: Int, rowId: Int, list: List<NetClient.Drama>) {
        val section = findViewById<View>(sectionId)
        val row = findViewById<LinearLayout>(rowId)
        row.removeAllViews()
        if (list.isEmpty()) {
            section.visibility = View.GONE
            return
        }
        val gap = (10 * resources.displayMetrics.density).toInt()
        list.forEachIndexed { i, drama ->
            val item = layoutInflater.inflate(R.layout.item_season, row, false)
            item.findViewById<TextView>(R.id.season_title).text = drama.title
            if (drama.cover.isNotEmpty()) {
                Glide.with(this).load(drama.cover)
                    .placeholder(android.R.color.darker_gray)
                    .error(android.R.color.darker_gray)
                    .into(item.findViewById(R.id.season_cover))
            }
            if (i > 0) {
                (item.layoutParams as LinearLayout.LayoutParams).marginStart = gap
            }
            item.setOnClickListener { openDrama(drama) }
            row.addView(item)
        }
        section.visibility = View.VISIBLE
    }

    /** 跳到对应剧集的详情页（不 finish 本页，返回键可回到当前剧）。 */
    private fun openDrama(drama: NetClient.Drama) {
        if (drama.id.isEmpty()) return
        startActivity(
            Intent(this, DetailActivity::class.java)
                .putExtra(EXTRA_SERIES_ID, drama.id)
                .putExtra(EXTRA_TITLE, drama.title)
                .putExtra(EXTRA_COVER, drama.cover)
        )
    }

    /**
     * 预热播放模型：串行、静默失败。
     *
     * 只预热首集与续播集两个 vid。并行打多个 vid 会让「空 body」按请求频率放大
     * （每个都是 12+ 次请求），串行则第一个成功后身份已放行，第二个通常一次命中。
     */
    private fun prewarmPlayModels() {
        if (episodes.isEmpty()) return
        val sorted = episodes.sortedBy { it.index }
        val firstVid = sorted.first().vid
        val resumeVid = if (lastEp > 0) {
            sorted.firstOrNull { it.index == lastEp }?.vid
        } else null
        scope.launch {
            withContext(Dispatchers.IO) {
                App.netClient.prewarmVideoModel(firstVid)
                if (resumeVid != null && resumeVid != firstVid) {
                    App.netClient.prewarmVideoModel(resumeVid)
                }
            }
        }
    }

    /**
     * 详情页主播放入口：封面整块点击与「立即播放」按钮共用。
     * 有观看进度（WatchHistory.lastEpisode）→ 起上次那集，播放器自动 seek；否则第 1 集。
     * 选集数据还没回来时给明确提示，不再静默——静默正是「点了没反应、不能播放」的观感来源。
     */
    private fun playPrimary() {
        val sorted = episodes.sortedBy { it.index }
        if (sorted.isEmpty()) {
            Toast.makeText(this, R.string.detail_play_wait, Toast.LENGTH_SHORT).show()
            return
        }
        val resume = if (lastEp > 0) sorted.firstOrNull { it.index == lastEp } else null
        playEpisode(resume ?: sorted.first())
    }

    /** 「继续观看」：直接进入上次那集，播放器会自动 seek 到上次位置。 */
    private fun resumePlay() {
        val ep = episodes.firstOrNull { it.index == lastEp } ?: episodes.firstOrNull() ?: return
        playEpisode(ep)
    }

    private fun playEpisode(ep: NetClient.Episode) {
        // 统一按集号升序排序，vid 列表与集号列表按下标一一对应
        val sorted = episodes.sortedBy { it.index }
        val pos = sorted.indexOfFirst { it.vid == ep.vid }.coerceAtLeast(0)

        val intent = Intent(this, PlayerActivity::class.java)
        intent.putExtra(PlayerActivity.EXTRA_SERIES_ID, seriesId)
        intent.putExtra(PlayerActivity.EXTRA_TITLE, seriesTitle)
        intent.putExtra(PlayerActivity.EXTRA_COVER, seriesCover)
        intent.putExtra(PlayerActivity.EXTRA_EPISODE_POS, pos)
        intent.putStringArrayListExtra(
            PlayerActivity.EXTRA_VID_LIST,
            ArrayList(sorted.map { it.vid })
        )
        intent.putIntegerArrayListExtra(
            PlayerActivity.EXTRA_EP_LIST,
            ArrayList(sorted.map { it.index })
        )
        startActivity(intent)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SERIES_ID = "series_id"
        const val EXTRA_TITLE = "title"
        const val EXTRA_COVER = "cover"
    }
}
