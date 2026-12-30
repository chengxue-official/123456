package com.houg.tv

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.C
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.lifecycle.Lifecycle
import com.houg.tv.net.HevcVeto
import com.houg.tv.net.HttpClientProvider
import com.houg.tv.net.NetClient
import com.houg.tv.playback.CencMp4Downloader
import com.houg.tv.playback.CencMp4Parser
import com.houg.tv.playback.CencMp4Remuxer
import com.houg.tv.playback.ClearKeyDrmCallback
import com.houg.tv.playback.HgDataSourceFactory
import com.houg.tv.util.AppLog
import com.houg.tv.util.DeviceInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * 播放器：ExoPlayer（media3），下载→CENC 解密去封装→播本地明文 mp4（HEVC hvc1 + AAC）。
 *
 * 交互（遥控器优先，无底部导航栏）：
 *  - OK 键           ：播放 / 暂停
 *  - 左右键          ：快退 / 快进 15 秒；长按按键重复事件会叠加步长（15s→30s→45s…）
 *  - 上 / 下键       ：上一集 / 下一集；刷短剧模式为上一部 / 下一部（换剧）
 *  - 菜单键          ：调出菜单（画面填充、弹幕开关、倍速、退出）
 *  - 返回键          ：手机单击退出；TV 双击退出（首次提示，2 秒内再按一次退出播放）
 *  - 任意按键        ：短暂显示顶部集信息与底部进度（自动隐藏，不抢焦点）
 */
class PlayerActivity : AppCompatActivity() {

    /** 全局 density/字号缩放（1280×720dp 设计画布），见 UiScale.warp */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(UiScale.warp(newBase))
    }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var seriesId: String

    /**
     * 取流时带给 net 层的 series_id（DETAIL_PARAM_FIX 用）。
     *
     * <p>v5 播放路由里混着详情端点（video_detail / multi_video_detail），它们只认单数
     * series_id，且只回剧集元数据。这里把已知的 series_id 传下去，net 层才知道能不能
     * 按正形发一次；懒加载未初始化时返回空串，net 层会跳过详情类候选。
     */
    private fun detailSeriesId(): String =
        if (::seriesId.isInitialized) seriesId else ""
    private lateinit var title: String
    private lateinit var cover: String
    private var vidList: List<String> = emptyList()
    private var epList: List<Int> = emptyList()
    /** 当前位置下标（0-based）：在 vidList/epList 间移动；显示集号取 epList[位置] */
    private var currentPos = 0

    /** 首播降档：AUTO 档无缓存时先用 720P 起播，后台备好高档再无缝切回。0=不降档 */
    private var startupCapHeight = 0
    /** 本集是否已经降档起播过（每集只降一次） */
    private var startupCapped = false
    /**
     * 播放器上当前挂着的 MediaItem 属于哪个位置（-1 = 还没起播过 / 已释放）。
     * 切集时先改 currentPos 再换片，prepare 前播放器里仍是上一集的内容；
     * 此期间读到的进度属于旧集，绝不能写到新集的历史里（会把旧集进度
     * 写成新集的续播点，下次进新集直接被 seek 到旧位置）。
     */
    private var loadedPos = -1
    private var playJob: Job? = null
    private var playGen = 0

    private var player: ExoPlayer? = null
    private var tracking = false
    /** 拖动进度条时预览的目标位置（ms）；0 表示无预览。松手后才真正 seek。 */
    private var seekBarPreviewMs = 0L
    /** 拖动进度条前是否处于播放态：松手后据此决定要不要自动恢复播放。 */
    private var wasPlayingBeforeSeek = false
    /** 切后台前记录的播放进度（ms），恢复时 seek 到该位置 */
    private var resumePosition = 0

    /** 视频真实宽高（onVideoSizeChanged 回调，未解析前为 0） */
    private var videoWidth = 0
    private var videoHeight = 0
    /** 从 mp4 tkhd 解析的显示宽高与旋转角（解密/缓存命中后设置，优先于 ExoPlayer 回调） */
    private var tkhdWidth = 0
    private var tkhdHeight = 0
    private var tkhdRotation = 0
    /**
     * 应播放状态：区分「用户主动暂停」与「起播过程中被切到后台」。
     * 起播完成时若已不可见则不应 auto-play；回前台时据此恢复，避免把用户
     * 手动暂停的播放强行续起。
     */
    private var shouldBePlaying = true
    /** 当前画幅模式下标，见 ASPECT_MODES */
    private var aspectMode = 0
    /**
     * 手机端「翻转」：true = 横屏播放（横版画幅短剧），false = 竖屏（默认）。
     * 落盘 player_prefs，下次进播放页沿用；TV 端不提供该项（电视本就横屏）。
     */
    private var landscapeOn = false
    /**
     * 当前清晰度档位下标，见 QUALITY_MODES。
     * 「自动」沿用设备能力判定（低端设备压 720），其余档位由用户显式指定上限。
     */
    private var qualityIndex = 0
    /** 本集实际取到的清晰度高度（videoModel 返回），0 表示未知（如命中本地缓存）。 */
    private var currentVariantHeight = 0
    /**
     * 运行期自适应清晰度上限（0 = 未触发）。
     *
     * <p>场景（2.2.4 线上/模拟器实证）：v5 只下发 encrypted=true 的 HEVC 档，
     * 弱解码器选 1080P 后「声音在走、画面冻住」——停滞看门狗判定为「仅画面」
     * 并把同一档反复重建，用户看到的就是「画面卡住，重新连接」。
     * 这类停滞是解码算力不足，不是流坏了，重建同档只会再卡；正确解法是降一档。
     * 只在「自动」清晰度下生效，用户显式选档时无条件尊重（切换清晰度会清零）。
     */
    private var stallCapHeight = 0
    /** 本集实际取到的编码（videoModel 返回，如 bytevc1/avc），空串表示未知（如命中本地缓存）。 */
    private var currentVariantCodec = ""
    /**
     * 本集是否已经渲染过首帧。用于识别「视频轨/解码器都就绪、但一帧都不出」的
     * AV1 有声黑屏（线上 au20esnxau，TCL MT5879 / OMX.MS.AV1.Decoder）。
     */
    private var firstFrameRendered = false
    /* ---- 取流归因（HgPlaySummary）：本集起播时刻 / 首帧耗时 / 是否已打总账 ----
     * 三处打点（firstframe / end / fail）共享同一份计数：计数器只在 NetClient 侧累加，
     * 打点只读，因此不会重复计数。hgEpisodeActive 是「本集总账未打」的闸门，
     * 任一处打完置 false；hgFirstFrameLogged 只守卫首帧那一行，不影响本集继续播放。 */
    private var hgPlayStartedAt = 0L
    private var hgFirstFrameMs = -1L
    private var hgEpisodeActive = false
    private var hgFirstFrameLogged = false

    /** AV1 集是否已经为「无首帧」自动切过一次软解（防无限重试）。 */
    private var av1SoftRetried = false
    /**
     * 本集服务端实际下发的可用清晰度高度集合（已剔除 bytevc2 与设备解不了的编码）。
     * 空集表示未知（命中本地缓存 / 还没取流），此时清晰度菜单不设限。
     */
    private var availableHeights: Set<Int> = emptySet()
    /** 用户刚切过清晰度：下次 STATE_READY 提示一次实际生效档位（服务端可能无该档而回退）。 */
    private var pendingQualityHint = false

    /** 本集起播时是否已经做过「续播 seek」（避免重复 seek 打断用户手动拖动） */
    private var resumedThisEpisode = false
    /**
     * 待执行的续播位置（ms）。
     *
     * ⚠️ 续播 seek 必须等 STATE_READY（duration 已知）再执行：prepare() 未完成时
     * duration 返回 C.TIME_UNSET（大负数），此时无法判断「上次位置是否已接近片尾」。
     * 旧实现在这里直接 seek，如果上次停在片尾附近（每集播完都会把片尾位置写进历史），
     * seek 过去立刻抛 STATE_ENDED → 被判"播完"自动跳下一集 → 下一集同样带着片尾
     * 续播点 → 连环跳集（用户反馈的恶性 bug）。
     */
    private var pendingResumeMs = 0L
    /** 正在切集：用于抑制切集瞬间的虚假 STATE_ENDED 回调 */
    private var switchingEpisode = false
    /** 本集起播是否已失败（解码/网络）。失败时上下键仍可切走，但不再自动跳集。 */
    private var currentEpisodeFailed = false
    /**
     * 当前集是否在用「边下边播」（明文片源直连 CDN）。
     * 为 true 时本地预加载要让出带宽，否则下一集的后台下载会把当前流播拖到缓冲。
     */
    private var streamingCurrent = false
    /**
     * 本集的边下边播是否已成功进入 STATE_READY。
     * 只有「还没播起来」的失败才回退整集下载；播到一半断流回退会从头重播，
     * 反而破坏观看进度，交给既有错误处理。
     */
    private var streamReady = false
    /**
     * 已从「边下边播」回退到「整集下载」的 vid#档位标记。
     * 同一集同一档位只回退一次，避免 CDN 不支持直连时反复失败重试。
     */
    private val streamFallbackKeys = HashSet<String>()
    /**
     * 本集是否为「加密源直连流播」（ClearKey + MediaDrm）。
     *
     * ⚠️ 2.0.7 起恒为 false：[streamUrlFor] 对加密变体一律返回 null（media3 1.4.1
     * 的 Mp4Extractor 不支持 CENC sample-table，直连必现
     * ERROR_CODE_PARSING_CONTAINER_MALFORMED，见该处注释）。仅在未来升级 media3
     * 后重新放行加密变体时才会为 true，届时 [startPlayback] 的 DRM 分支才会生效。
     */
    private var streamEncrypted = false
    /** 加密流播用的 CENC-AES-128 密钥；2.0.7 起恒为 null（加密变体不再直连流播）。 */
    private var streamCencKey: ByteArray? = null
    /**
     * 因「本地缓存文件损坏」已自动删档重下过的 vid。
     * 每个 vid 只自愈一次，避免文件反复下坏时陷入「下载→失败→再下载」死循环。
     */
    private var ioRetriedVid: String? = null
    /**
     * 因「解码器初始化失败」已自动切软解重试过的 vid。
     * 每个 vid 只自动切一次——真不支持时（片源只有 HEVC 且软解也扛不住）
     * 反复重建播放器只会让用户看到无限闪烁。
     */
    private var autoSoftFailoverVid: String? = null
    /** 因「解码失败」已按原档重取流重试过的 vid（第一级自愈，不否决 HEVC）。 */
    private var autoDecodeRetryVid: String? = null
    /**
     * 因「解码失败」已自动排除 HEVC 重取流过的 vid（第二级自愈）。
     * 升级链：硬解失败 → 先删缓存原档重试（不动编码选择）；
     * 若仍失败 → 运行期否决 HEVC 重取 H.264；再失败 → 切软解重试一次；再失败 → 报错终态。
     */
    private var autoHevcSkipVid: String? = null

    // ===== 软解分级策略（按 RAM 决定「能不能软解 / 软解到多少 P」） =====

    /**
     * 「H.264 变体也救不回」之后的整体降档上限（像素高），替代路径②。
     * >0 时 [maxVariantHeight] 会把它并进取流上限（之后每集都压到该档）；
     * 切集时清空（见 [switchEpisode]），不跨集污染。
     */
    private var lowMemAltCapHeight = 0

    /**
     * 软解分级决策缓存：每次进 Activity 只读一次 /proc/meminfo。
     * 详见 [computeSoftDecodeTier]。
     */
    private val softDecodeTier: SoftDecodeDecision by lazy { computeSoftDecodeTier() }

    /** 上一次已经打过日志的分级决策（同一决策不重复刷，见 [logSoftDecodeDecision]）。 */
    private var softDecisionLogged: SoftDecodeDecision? = null

    /**
     * 切集抑制的安全兜底：STATE_READY / onPlayerError 理论上都会解除抑制，
     * 但为了防任何未知的卡死路径（如某些 ROM 回调丢失），切集时同时挂一个
     * 延迟任务，到点强制解除——上下键永不能被锁死。
     */
    private val switchGuardRunnable = Runnable {
        if (switchingEpisode) {
            AppLog.d("PlayerActivity", "切集抑制超时（兜底解除）")
            switchingEpisode = false
        }
    }
    /** 上次写观看历史的时间戳（节流，避免 500ms 一次写盘） */
    private var lastHistoryWrite = 0L
    /** 切集起点：READY 时用它打「切集耗时」，线上据此判断连播是否真的无感 */
    private var switchStartedAt = 0L
    /** 上次按返回键的时间戳（双击退出判定） */
    private var lastBackPressed = 0L

    // ===== 手机端上下滑切集（抖音式） =====
    /** 本次手势按下点（px，相对 Activity 根视图） */
    private var swipeDownX = 0f
    private var swipeDownY = 0f
    /** 本次手势是否已判定为纵向滑动（够长且明显压过横向） */
    private var swipeCandidate = false

    private lateinit var videoContainer: AspectRatioFrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var topBar: View
    private lateinit var controlBar: View
    private lateinit var menuPanel: View
    private lateinit var seekBar: SeekBar
    private lateinit var episodeInfo: TextView
    private lateinit var positionText: TextView
    private lateinit var durationText: TextView
    private lateinit var toastHint: TextView
    private lateinit var menuFill: TextView
    private lateinit var menuRotate: TextView
    private lateinit var menuQuality: TextView
    private lateinit var menuDanmaku: TextView
    private lateinit var menuDanmakuSize: TextView
    private lateinit var menuDanmakuArea: TextView
    /** 弹幕字号档位下标，见 DANMAKU_SCALES（0 小 / 1 中 / 2 大） */
    private var danmakuScaleIndex = 1
    /** 弹幕区域档位下标，见 DANMAKU_AREAS（0 上部 / 1 中部 / 2 全屏） */
    private var danmakuAreaIndex = 1
    private lateinit var menuSpeed: TextView
    private lateinit var menuEpisodes: TextView
    private lateinit var menuDecoder: TextView
    private lateinit var menuFavorite: TextView
    private lateinit var menuDetail: TextView
    private lateinit var menuExit: TextView
    private lateinit var btnMenu: TextView
    /** 顶栏右上角的菜单入口（TV：遥控器无菜单键时的替代入口）。 */
    private lateinit var btnMenuTop: TextView
    /** 顶栏时钟（TV 全屏无状态栏，暂停/操作时显示当前时间）。 */
    private lateinit var clockText: TextView
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val clockTick = object : Runnable {
        override fun run() {
            clockText.text = clockFormat.format(Date())
            // 先清掉待执行的重复投递（showControls 会主动对齐一次），再挂下一次
            handler.removeCallbacks(this)
            // 对齐整分刷新，不逐秒空转
            handler.postDelayed(this, 60_000L - System.currentTimeMillis() % 60_000L)
        }
    }
    private lateinit var progress: View
    /** 加载指示器外层（含文案）：电视 ROM 上 ProgressBar 的动画常不跑，只看得到一个白块 */
    private var spinAnimator: android.animation.ObjectAnimator? = null
    private lateinit var errorPanel: View
    private lateinit var errorText: TextView
    private lateinit var errorRetry: TextView
    private lateinit var danmakuView: DanmakuView

    // ===== 刷短剧（feed）模式：抖音式连续流 =====
    /**
     * feed 模式：[feedIds] 是推荐流的 series_id 列表（MainActivity 已随机打乱），
     * [feedIndex] 指当前剧。进去先拉第一部的集列表开播；一部播完自动接下一部，
     * 上下键在「上一部/下一部」间切换（同剧内的集切换交给自动连播与选集弹窗）。
     * 普通模式这三个字段为 null，行为与旧版完全一致。
     */
    private var feedIds: List<String>? = null
    /** 与 [feedIds] 一一对应：每部剧的标签（口味记忆用，可为空） */
    private var feedTags: List<List<String>>? = null
    private var feedTitles: List<String>? = null
    private var feedCovers: List<String>? = null
    private var feedIndex = -1
    /** feed 推荐流翻页游标：存量播完时向服务端再要一页，实现无限刷 */
    private var feedOffset = 0
    private var feedSession = ""
    private var feedHasMore = true
    /** feed 拉取去重（连播触发与手动触发可能重叠） */
    private var feedOpening = false
    /** feed 翻页去重（与 feedOpening 分开：翻页不该挡换剧） */
    private var feedPaging = false
    /** 连续拉不到剧的部数（空剧/失败），达到存量总数就停住，避免打转 */
    private var feedEmptyStreak = 0

    // ===== 选集弹窗 =====
    private lateinit var epPickerRoot: View
    private lateinit var epPickerTitle: TextView
    private lateinit var epPickerRange: TextView
    private lateinit var epGrid: GridLayout
    private lateinit var epBtnClose: TextView
    private lateinit var epBtnJump: TextView
    private lateinit var epBtnPrev: TextView
    private lateinit var epBtnNext: TextView
    /** 弹窗当前页（组）起始集号（0-based，页内第一集） */
    private var epGroupStart = 0
    /** 弹窗内的格子视图缓存（每页 20 个），复用避免反复 new */
    private val epCells = ArrayList<TextView>()

    private var speedIndex = 2
    private var danmakuEnabled = true

    /** 快进基础步长（设置页可选 10/15/30/60s，默认 15s；长按重复时按此递增） */
    private var seekStepMs = QUICK_SEEK_MS

    /** 播完自动连播（设置页可关；关闭后播完停在最后一帧由用户手动切集） */
    private var autoNext = true
    /**
     * 解码方式：true=软解（强制走 Audio/Video 软解码器），false=硬解（默认，交给系统 MediaCodec）。
     * 老盒子/投影仪上硬解 HEVC 常出现花屏、绿边、解码器初始化失败，用户可在播放菜单里切软解救急。
     */
    private var decoderSoft = false
    /**
     * 本集实际启用的解码器是否为软件解码（OMX.google.* / c2.android.*）。
     * 软解期间解码本身就在抢 CPU 与堆，再叠加下一集的下载+重封装，1.3GB 老盒子
     * 会被直接压到 OOM（线上 Skyworth 9R59 / Android 5.1.1：空闲堆仅 5MB 时
     * 申请 21MB → 起播失败），故软解期间不预载。
     */
    private var softDecoding = false
    /** 弹幕服务端 cursor 链状态：沿上一页 cursor 连续翻页，不能按本地 30s 窗口反复 cursor=""（服务端会忽略 start_offset_time 只回第一页）。 */
    private var danmakuCursor = ""
    private var danmakuChainNextMs = 0L
    private var danmakuEndReached = false
    private var danmakuChainInFlight = false
    private var danmakuChainAttempts = 0
    private var danmakuNextRetryAt = 0L
    private var danmakuJob: Job? = null
    /**
     * 预加载：串行预取协程句柄 + 运行标记。
     * 只预取「下一集」：真机日志（docs/qa/applog-64bit.txt）证明取流空 body 是服务端
     * 按请求频率的瞬时抖动，预取窗口越大，单位时间 video_model 请求越密，越容易把
     * 偶发空 body 打进「HG 接口未放行本机」（BUG-127）。砍到 1 集既保留「下一集秒开」
     * 的核心收益，又把每集周期的取流请求从 6 次降到 2 次。
     * "是否已预取" 以本地缓存文件实际存在为准（自校正，不依赖内存集合，
     * 避免清理缓存后内存标记变脏导致漏取）。
     */
    private var prefetchJob: Job? = null
    @Volatile private var prefetchRunning = false
    /**
     * 预取协程「当前这一集」正在下载的 vid（null = 不在下载中）。
     *
     * 起播切集时用它判断在途预取的目标是否正好是本集：自动连播是最常见时序
     * （预取目标 = 下一集 = 马上要播的这一集），此时取消重下等于把这集的
     * 下载时间从头再算一遍，转圈直接翻倍。改为等它落盘后命中缓存。
     */
    @Volatile private var prefetchTargetVid: String? = null
    /**
     * 预取失败退避：vid → 下次可重试时间。
     * 旧实现是永久 Set，一次瞬断（线上 VIDAA_TV 2.0.6 的 `stream was reset: CANCEL`）
     * 就把这一集永久拉黑，且拉黑不打日志，看起来像「预加载从没跑过」——
     * 19 集连播全程 0 命中，每集都要现场取流+整集下载。改为带时间的退避。
     */
    private val prefetchRetryAt = mutableMapOf<String, Long>()
    /**
     * 播放器当前正在读的本地明文缓存文件（http 流播 / 未起播时为 null）。
     * 预取发布成品时绝不覆盖它：预取晚于本集起播完成时（放弃等待后残留的僵尸任务）
     * 直接改名会打断正在读的播放文件。
     */
    @Volatile private var activeClearFile: File? = null
    /**
     * 媒体 CDN 限流（HTTP 429）冷却截止时间。
     * 线上 1.1.3 MiTV 日志：预加载撞 429 后仍逐集推进，连环请求把限流窗口一直续着，
     * 用户切集时全部失败只能杀进程。命中 429 后暂停预加载到该时间点。
     */
    @Volatile private var mediaCooldownUntil = 0L
    @Volatile private var mediaCooldownActive = false

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                // 真正就绪：此刻起才是可信的播放状态，解除切集抑制。
                // 不能提前在 startPlayback() 末尾复位——prepare() 是异步的，
                // 解码器初始化期的 STATE_ENDED 会在那之后才投递过来，抑制窗口太短会漏。
                Player.STATE_READY -> {
                    releaseSwitchGuard()
                    // 流播已成功打开：之后即使断流也不再自动回退下载（回退会从头重播）
                    streamReady = true
                    try {
                        maybeStartStartupBoost()
                    } catch (t: Throwable) {
                        AppLog.e("PlayerActivity", "首播升级逻辑异常（已忽略）", t)
                    }
                    // 解码就绪：转圈可以收了（首帧通常紧随其后；这里兜住个别
                    // 机型首帧回调缺失的情况，避免转圈盖在画面上）
                    hideLoading()
                    // 参考 HGTV MainActivityPlayer：STATE_READY 时必须确认视频轨真的被选中。
                    // 有些资源只解出音频轨（如 bytevc2/AV1 那类容器里没可用视频 track），
                    // 此时 ExoPlayer 照样进 READY，用户看到的是「有声音的黑屏」——
                    // 这比直接报错更糟，因为进度条一直在走，看起来像正常播放。
                    if (hasVideoTrack()) {
                        // 【检验环节4】READY 且视频轨确认被选中，记录实际解码到的格式
                        logReadyVideoTrack()
                        armAv1FirstFrameWatch()
                        if (switchingEpisode) {
                            // 连播/手动切集的真实等待时长：命中预加载应在 100ms 级，
                            // 秒级说明预加载没跑起来（线上据此定位「变卡」）
                            AppLog.d("PlayerActivity", "切集就绪 耗时="
                                    + (System.currentTimeMillis() - switchStartedAt) + "ms")
                        }
                        applyPendingResume()
                        notifyQualityIfNeeded()
                        // 预加载提前到「本集就绪」：当前集播的是本地明文文件，CDN
                        // 带宽全程空闲；越早把后面几集拉进缓存，用户中途划走时越可能
                        // 命中缓存——这是「无感切集」的前提。后台起播（用户已按主页）
                        // 不预取，避免后台跑流量。
                        // feed 模式预下载「下一部」，普通模式预取「下一集」
                        if (isVisibleNow()) {
                            if (feedIds != null) prefetchFeedNext() else prefetchNext()
                        }
                    } else {
                        onNoVideoTrack()
                    }
                }
                Player.STATE_ENDED -> onEpisodeComplete()
            }
        }

        override fun onVideoSizeChanged(size: androidx.media3.common.VideoSize) {
            // 画幅变化 = 解码器刚被重配（换档 / 首播升级 / 重建播放器）：从这一刻起给停滞看门狗
            // 一个宽限期，别把「新解码器还没出第一帧」的 1~2s 空窗判成画面停滞。
            videoPipelineRebuiltAt = System.currentTimeMillis()
            // tkhd 解析结果优先（解密时已拿到，含旋转元数据）；无 tkhd 时回退 ExoPlayer 回调
            if (tkhdWidth > 0 && tkhdHeight > 0) {
                if (tkhdRotation == 90 || tkhdRotation == 270) {
                    // 竖屏旋转流：tkhd 原始宽高是横向的（如 1920x1080），显示时需互换
                    videoWidth = tkhdHeight
                    videoHeight = tkhdWidth
                } else {
                    videoWidth = tkhdWidth
                    videoHeight = tkhdHeight
                }
            } else {
                videoWidth = size.width
                videoHeight = size.height
            }
            applyAspectRatio()
            // 实际画面尺寸到手后刷新「当前 xxP」：竖屏片要按短边显示（1080x1924 → 1080P）
            updateQualityLabel()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            // 边栏只在「暂停」与「拖动进度条」时常驻；恢复播放立即收起。
            if (isPlaying) {
                handler.removeCallbacks(hideControlsRunnable)
                if (!tracking) {
                    topBar.visibility = View.GONE
                    controlBar.visibility = View.GONE
                }
            } else if (!switchingEpisode
                    && player?.playbackState == Player.STATE_READY) {
                // 只有「真正就绪且处于暂停」才算用户暂停；起播/切集的缓冲态
                // （IDLE/BUFFERING）即便 isPlaying=false 也不弹边栏。
                showControls()
            }
        }

        override fun onRenderedFirstFrame() {
            firstFrameRendered = true
            // 取流归因：首帧耗时只记第一次（切档重建不会再算一次起播）
            if (hgFirstFrameMs < 0L && hgPlayStartedAt > 0L) {
                hgFirstFrameMs = System.currentTimeMillis() - hgPlayStartedAt
            }
            lastVideoFrameAt = System.currentTimeMillis()
            videoPipelineRebuiltAt = lastVideoFrameAt
            stallQuietUntil = 0L
            stallFrameConfirm = 0
            AppLog.d("PlayerActivity", "首帧渲染 编码=" + currentVariantCodec + playbackTag())
            // 取流归因：首帧出来立刻打一条 state=firstframe（不再等退出才打总账）
            emitHgPlaySummary("firstframe", "rendered")
            // 真正出画面的那一刻才收起转圈（无感切集的核心：有画面就不该有 loading）
            hideLoading()
        }

        /**
         * 拖动 / seek / 换档后时间轴会跳变，画面在跳变瞬间本来就是空的：
         * 重置「画面链路刚重建」基准，让看门狗进入 [HG_WARMUP_MS] 宽限期。
         * 没有这一步时，用户在 1.0x 下拖一下进度条就可能触发一次「仅画面停滞」误判。
         */
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            val now = System.currentTimeMillis()
            videoPipelineRebuiltAt = now
            lastVideoFrameAt = now
            stallSampleAt = now
            stallSamplePos = newPosition.positionMs
            stallFrameConfirm = 0
        }

        override fun onPlayerError(error: PlaybackException) {
            hideLoading()
            // ⚠️ 解码失败的终态是 STATE_IDLE，永远不会再进 STATE_READY。
            // 若不复位切换抑制标记，switchingEpisode 会永久为 true，
            // 用户按上下键切集将被永久拦截（只有退出播放页才能恢复）。
            currentEpisodeFailed = true
            releaseSwitchGuard()

            // ===== 边下边播回退：流播阶段出错就改走「整集下载 + 本地解密」 =====
            // 典型场景：CDN 不支持 Range、直连 403、首帧前断流。同一集同一档位
            // 只回退一次，之后固定走下载模式，避免「流播失败 → 下载 → 再失败」死循环。
            // 解码类错误不在此处理：交给下面既有的解码自愈链（换编码 / 切软解）。
            // 加密流播（ClearKey）例外：DRM 不兼容时也可能表现为解码失败，但必须回退
            // 整集下载，绝不能走下面的「排 HEVC / 切软解」自愈链（那会误伤本机解码能力）。
            if (streamingCurrent && !streamReady && (!isDecodeFailure(error) || streamEncrypted)) {
                streamingCurrent = false
                val vid = vidList.getOrNull(currentPos)
                if (vid != null) {
                    val key = vid + "#" + cacheTag()
                    if (streamFallbackKeys.add(key)) {
                        AppLog.d("PlayerActivity", "边下边播失败(" + error.errorCodeName
                                + ")，回退整集下载 vid=" + vid)
                        currentEpisodeFailed = false
                        playCurrent()
                        return
                    }
                }
            }

            // ===== 错误分类：I/O 类不是解码问题，别误导用户换设备 =====
            // 线上反馈：VIDAA_TV 报「当前设备可能不支持 H.265 解码
            // (ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)」，但该码属于
            // androidx.media3 的 **IO 分支**（读本地文件越界），与解码器无关。
            // 真因是明文缓存文件损坏/被截断（下载中途进程被杀、磁盘写满等），
            // 而 findCachedClearFile 只看"存在且 >1KB"就会命中坏文件 →
            // 每次进这一集都失败，看起来像"设备不支持"，其实删掉重下即可。
            if (isLocalFileCorruption(error)) {
                val badVid = vidList.getOrNull(currentPos)
                if (badVid != null && badVid != ioRetriedVid) {
                    ioRetriedVid = badVid
                    AppLog.d("PlayerActivity", "疑似本地缓存损坏(" + error.errorCodeName
                            + ")，删除重下 vid=$badVid")
                    try {
                        clearFile(badVid).delete()
                    } catch (e: Throwable) {
                        AppLog.d("PlayerActivity", "删除坏缓存失败: " + (e.message ?: ""))
                    }
                    // 删完直接重新起播本集（playCurrent 会走完整取流+下载+解密路径）。
                    // 每个 vid 只自动重试一次，避免反复失败时陷入下载循环。
                    currentEpisodeFailed = false
                    playCurrent()
                    return
                }
                showError("视频文件异常，请检查设备存储空间后重试（" + error.errorCodeName + "）",
                        reason = "io_corrupt")
                return
            }

            // ===== 解码失败自愈（有界三级升级）=====
            // 线上日志（DWIN-380P / 华为 Android 12）：HG下发的 1080p 变体是
            // bytevc1(HEVC)，该机 HEVC 硬解初始化失败 → 黑屏。
            // videoModel 已优先给「探测不支持 HEVC」的设备选 H.264，但仍兜不住两点：
            // ① 探测误判（ROM 谎报支持）；② 片源只有 HEVC 一档。
            //
            // 旧实现只有「切软解」一级，且不删缓存 —— rebuildPlayer→playCurrent
            // 会命中同一份 HEVC 缓存文件，软解面对同一码流同样失败，于是
            // 「重建→失败→再重建」原地打转（日志 18:39:16~18:39:18 两秒内往返 4 次）。
            // 现在三级，每级都先删缓存、且只在本 vid 上升级一次：
            //   一级：只删缓存按原档重取流重下，**暂不否决 HEVC**
            //        （DECODER_INIT_FAILED 在低配盒子上多为瞬时失败，见下）
            //   二级：同一集再失败 → 运行期否决 HEVC + 重取流（多半是选流错，H.264 硬解即可）
            //   三级：二级仍失败 → 切软解再试一次
            //   终态：三级都用尽仍失败 → 报可读错误，不再重建
            if (isDecodeFailure(error)) {
                val vid = vidList.getOrNull(currentPos)
                // 无论走到哪一级，先清掉这份坏缓存：
                // 缓存里就是解不动的码流，留着只会让下次重试继续命中它。
                if (vid != null) {
                    // BUG-103：只删当前档位不够——disableHevc 之后若命中另一档位
                    // （用户切换过清晰度）遗漏的 HEVC 缓存，仍会原样再失败一次。
                    deleteAllCachedClearFiles(vid)
                }

                // 一级：原档重取流重下，先不否决 HEVC。
                // 线上 ChangHong 2.1.8：同一次会话里 OMX.hisi HEVC 硬解成功初始化 50+ 次，
                // 14:39:01 一次 480P 初始化失败就立刻 disableHevc()——红果这条梯子
                // 五档全是 HEVC，否决后 sortVariantsForDevice 只能「升序选最低档」，
                // 本会话之后每集都被锁死 360P（明明硬解 720P 一直好好的）。
                // 瞬时失败先用同样的档重试一次，才是对代价最小的响应。
                if (vid != null && autoDecodeRetryVid != vid) {
                    autoDecodeRetryVid = vid
                    // 持久化解码否决记账：第一次失败只累计；同一集再失败时由下面的
                    // 二级 disableHevc 再记一次，两次即达阈值落盘（重启后仍只挑 H.264）。
                    noteHevcDecodeFailure("decode_retry1:" + error.errorCodeName)
                    AppLog.d("PlayerActivity", "解码失败(" + error.errorCodeName
                            + ")，清缓存按原档重取流重试（暂不否决 HEVC）vid=" + vid)
                    toast("画面解码失败，正在重试")
                    currentEpisodeFailed = false
                    replayCurrentEpisode()
                    return
                }
                // 二级：同一集二次失败 → 判定本机真解不动这个码流，运行期否决 HEVC 后重取流
                if (vid != null && autoHevcSkipVid != vid) {
                    autoHevcSkipVid = vid
                    try {
                        // 传 this 落盘：累计阈值后即便进程重启也默认要 H.264
                        // 注意此处是匿名 Listener 内部，必须显式限定外层 Activity
                        NetClient.disableHevc(this@PlayerActivity,
                                "decode_retry2:" + error.errorCodeName)
                    } catch (e: Throwable) {
                        AppLog.d("PlayerActivity", "disableHevc 失败: " + (e.message ?: ""))
                    }
                    AppLog.d("PlayerActivity", "解码失败(" + error.errorCodeName
                            + ")，本机连续解不动，排除 HEVC 后重取流重试 vid=" + vid)
                    toast(getString(R.string.decoder_retry_avc))
                    currentEpisodeFailed = false
                    replayCurrentEpisode()
                    return
                }
                // 三级：切软解重试一次
                if (vid != null && autoSoftFailoverVid != vid && !decoderSoft) {
                    // 守卫（B9）：低内存设备软解高分辨率 HEVC 预期 OutOfMemoryError
                    // （线上 1994MB 的 VIDAA 电视软解 1080p 实测），不再白切一次。
                    // 分级后：≥3GB 不限高；2~3GB 允许但强制 ≤720P + 低缓冲；
                    // <2GB 仍拒绝自动软解，但先走 H.264 变体 / 整体降档，全部失败才报错。
                    val hevcCodec = currentVariantCodec.contains("bytevc1")
                            || currentVariantCodec.contains("h265")
                            || currentVariantCodec.contains("hevc")
                    if (hevcCodec && currentVariantHeight > 480) {
                        // ── 冲突裁决（integ/32bit-v5，2026-12-29）────────────────────────
                        // fix/softdecode-lowmem 与 fix/hevc-lowmem-soft 改的是同一道守卫，
                        // 语义互补而非互斥，故两套判定都保留，用 [HEVC_LOWMEM_SOFT_ENABLED]
                        // 选路（默认 true = 走低内存分级放行）：
                        //   路 B（true）：[decideHevcSoftFailover]——按「有无 HEVC 硬解 /
                        //     height≤720p / 可用内存>400MB」放行软解，解决 2GB 机
                        //     （MI PAD / Tegra K1）硬解没起来 + 软解被拦 = 黑屏；
                        //   路 A（false）：[softDecodeTier]——按总内存三档
                        //     （≥3GB 不限高 / 2~3GB ≤720P + 低缓冲 / <2GB 拒绝）。
                        // 两路的「拒绝之后去处」也都保留：能走 H.264 变体 / 整体降档就先走
                        // （[tryLowMemoryAlternatives]），替代全部用尽才报可读错误。
                        // 结果：两根分支的原有行为都可达，没有为了消冲突删任何一方逻辑。
                        if (HEVC_LOWMEM_SOFT_ENABLED) {
                            // 路 B：低内存机 HEVC 分级软解放行（fix/hevc-lowmem-soft）
                            val lowmem = decideHevcSoftFailover(currentVariantHeight)
                            logSoftDecodeDecision("soft-failover-lowmem vid=" + vid
                                    + " variant=" + currentVariantHeight + "p codec=" + currentVariantCodec)
                            if (!lowmem.allow) {
                                AppLog.e("PlayerActivity", "HgHevcLowmem decision=deny height="
                                        + currentVariantHeight + " availMb=" + lowmem.availMb
                                        + " hw=" + lowmem.hw + " reason=" + lowmem.reason
                                        + " vid=" + vid, null)
                                if (SOFT_DECODE_TIERED_ENABLED) {
                                    AppLog.e("PlayerActivity", "HEVC " + currentVariantHeight
                                            + "p 软解被分级策略拒绝，走替代路径（H.264 变体/降档）vid=" + vid, null)
                                    tryLowMemoryAlternatives(vid, softDecodeTier)
                                } else {
                                    AppLog.e("PlayerActivity", "HEVC " + currentVariantHeight
                                            + "p 软解预期 OOM（低内存设备，已重取流仍下发 HEVC），跳过软解自救 vid=" + vid, null)
                                    showError(getString(R.string.decoder_hevc_soft_oom), reason = "soft_oom")
                                }
                                return
                            }
                            if (lowmem.soft) {
                                AppLog.d("PlayerActivity", "HgHevcLowmem decision=allow-soft height="
                                        + currentVariantHeight + " availMb=" + lowmem.availMb
                                        + " hw=" + lowmem.hw + " reason=" + lowmem.reason
                                        + " vid=" + vid)
                            }
                            // 中档限高（fix/softdecode-lowmem 的 2~3GB ≤720P 仍生效）：
                            // 当前 HEVC 档高于软解限高 → 先降档再软解（硬解已证明不行）
                            val capHeight = softDecodeTier.maxHeight
                            if (capHeight > 0 && currentVariantHeight > capHeight) {
                                AppLog.d("PlayerActivity", "HEVC " + currentVariantHeight
                                        + "p 超软解限高 " + capHeight + "p，改为 ≤"
                                        + capHeight + "p 软解 vid=" + vid)
                                autoSoftFailoverVid = vid
                                decoderSoft = true
                                updateDecoderLabel()
                                toast(getString(R.string.decoder_auto_soft_capped, capHeight))
                                currentEpisodeFailed = false
                                rebuildPlayer()
                                return
                            }
                        } else {
                            // 路 A：按总内存三档分级（fix/softdecode-lowmem）
                            val decision = softDecodeTier
                            logSoftDecodeDecision("soft-failover vid=" + vid
                                    + " variant=" + currentVariantHeight + "p codec=" + currentVariantCodec)
                            if (!decision.allow) {
                                if (!SOFT_DECODE_TIERED_ENABLED) {
                                    // 总开关关闭：严格回到旧行为（直接给可读错误终态）
                                    AppLog.e("PlayerActivity", "HEVC " + currentVariantHeight
                                            + "p 软解预期 OOM（低内存设备，已重取流仍下发 HEVC），跳过软解自救 vid=" + vid, null)
                                    showError(getString(R.string.decoder_hevc_soft_oom),
                                            reason = "soft_oom")
                                    return
                                }
                                AppLog.e("PlayerActivity", "HEVC " + currentVariantHeight
                                        + "p 软解被分级策略拒绝（RAM<2GB 预期 OOM），走替代路径 vid=" + vid, null)
                                tryLowMemoryAlternatives(vid, decision)
                                return
                            }
                            // 中档：当前 HEVC 档高于软解限高 → 先降档再软解（硬解已证明不行）
                            if (decision.maxHeight > 0 && currentVariantHeight > decision.maxHeight) {
                                AppLog.d("PlayerActivity", "HEVC " + currentVariantHeight
                                        + "p 超软解限高 " + decision.maxHeight + "p，改为 ≤"
                                        + decision.maxHeight + "p 软解 vid=" + vid)
                                autoSoftFailoverVid = vid
                                decoderSoft = true
                                updateDecoderLabel()
                                toast(getString(R.string.decoder_auto_soft_capped, decision.maxHeight))
                                currentEpisodeFailed = false
                                rebuildPlayer()
                                return
                            }
                        }
                    }
                    autoSoftFailoverVid = vid
                    AppLog.d("PlayerActivity", "解码失败(" + error.errorCodeName
                            + ")，自动切软解重试 vid=" + vid)
                    // 不把自动切换落盘：这是「本机这一集」的临时自救，不该改变
                    // 用户在其他剧集上的默认解码偏好（手动切换才落盘）。
                    decoderSoft = true
                    updateDecoderLabel()
                    toast(getString(R.string.decoder_auto_soft))
                    currentEpisodeFailed = false
                    rebuildPlayer()
                    return
                }
            }
            showError(describePlaybackError(error), reason = "decode")
        }
    }

    /** 上次记录丢帧日志的时间：进度回调很密集，限流避免日志被刷爆。 */
    private var lastDropLogAt = 0L

    /** 上次记录「画面渲染落后」日志的时间（见 [frameAnalytics] 的偏移回调）。 */
    private var lastDriftLogAt = 0L

    /**
     * 最近一次有视频帧真正渲染出来的时间（[frameAnalytics] 的帧偏移回调刷新）。
     * 「声音照走、画面停住」的判定依据，见 [checkVideoStall]。
     */
    @Volatile
    private var lastVideoFrameAt = 0L

    /** 进度看门狗的两个采样点：上次采样到的播放位置 / 该位置最后一次变化的时间。 */
    private var stallSamplePos = 0L
    private var stallSampleAt = 0L

    /** 本集已执行过的停滞自救次数（第一次 seek，第二次弃缓存重建播放器）。 */
    private var stallRecoveries = 0

    /** 本集已重建播放器的次数：上限 [STALL_MAX_REBUILDS] 次，防止源本身坏掉时无限重建。 */
    private var stallRebuilds = 0

    /** 上次自救时间：两次自救之间至少间隔 [STALL_RECOVER_GAP_MS]，避免 500ms 轮询连环触发。 */
    private var lastStallRecoverAt = 0L

    /** 最近一次实际启用的视频解码器名（停滞日志用，线上据此判断是不是厂商解码器楔死）。 */
    @Volatile
    private var lastDecoderName = ""

    // ============ 「仅画面停滞」修复（fix/stall-render）新增状态 ============

    /**
     * 逐帧心跳的帧序号（与 [lastVideoFrameAt] 配套）。
     * 只看时间戳分不清「回调没来」和「回调来了但同一帧重复上屏」；有了序号，
     * 自救前可以先确认解码器**确实一帧新画面都没输出**（见 [checkVideoStallFixed]）。
     */
    @Volatile
    private var videoFrameSeq = 0L

    /** 「仅画面」帧停的连续确认次数：500ms 轮询一次，确认 [HG_FRAME_CONFIRM_SAMPLES] 次才动作。 */
    private var stallFrameConfirm = 0

    /** 首次确认帧停时的播放位置，用来区分「仅画面冻结」（位置还在走）与「整体冻结」。 */
    private var stallFrameConfirmPos = 0L

    /** 递进式自救已走到第几级（0 = 本集还没动过），见 [escalateStall]。 */
    private var stallLadderStep = 0

    /** 当前自救阶梯属于哪一集（[vidList] 里的 vid）：换集才清零，同集内重建继续往下一级走。 */
    private var stallLadderVid = ""

    /** 「换 Surface」这一级只做一次（换过还不行就只能重进播放器了）。 */
    private var stallSurfaceSwapped = false

    /** 自救动作后的静默期：给新解码器出首帧的时间，期间不判定停滞。 */
    private var stallQuietUntil = 0L

    /** 画面链路（解码器 / Surface / 画幅）最近一次被重建的时间，宽限见 [HG_WARMUP_MS]。 */
    private var videoPipelineRebuiltAt = 0L

    /** 自救阶梯已耗尽并打过日志，之后不再每 500ms 刷一行。 */
    private var stallGaveUp = false

    /** 软解降速提示是否已经弹过（每次进入播放器只提醒一次，不每集都弹）。 */
    private var softSpeedCapNotified = false

    /** 最近一次真正下发给播放器的倍速，用于解码方式切换后重新对齐。 */
    private var lastAppliedSpeed = -1f

    /**
     * 帧率/解码诊断：记录实际启用的解码器与会话内丢帧。
     * 「感觉帧数不高」时先看这两条——解码器是硬解还是 c2.android 软解、有没有持续丢帧。
     */
    /**
     * 逐帧心跳（可靠版）。
     *
     * <p>为什么不用 AnalyticsListener.onVideoFrameProcessingOffset 当心跳：模拟器/部分
     * 厂商解码器根本不回调它（2026-11-25 实测：日志报「帧停 5.1s」，同时连拍截图画面
     * 每帧都在变），导致看门狗误判「画面停滞」，然后自己 seek/重建——用户看到的
     * 「画面卡住，正在重新连接」其实是自救动作造成的。
     *
     * <p>VideoFrameMetadataListener 由 MediaCodecVideoRenderer 在**每一帧即将上屏时**
     * 调用，是真正可靠的逐帧信号。
     */
    private val frameHeartbeat = androidx.media3.exoplayer.video.VideoFrameMetadataListener {
            _, _, _, _ ->
        lastVideoFrameAt = System.currentTimeMillis()
        videoFrameSeq++
    }

    private val frameAnalytics = object : AnalyticsListener {
        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            // 软解判定：google / software / sw. 前缀都是平台软解码器。
            // API≥29 的 AOSP 软解叫 c2.android.*（部分机型 c2.google.*），
            // 不含上面的关键字，漏判会让软解期倍速不封顶、预载不关（BUG-135）。
            // 用于预载开关（软解 + 预载并发会把低内存盒子压到 OOM，见 softDecoding）。
            val n = decoderName.lowercase()
            lastDecoderName = decoderName
            softDecoding = n.contains("google") || n.contains("software") || n.contains("sw.")
                    || n.contains("c2.android") || n.contains("c2.google")
            AppLog.d("PlayerActivity", "视频解码器=" + decoderName
                    + " 初始化耗时=" + initializationDurationMs + "ms"
                    + if (softDecoding) "（软解：解码性能不足时会掉帧，画面可能落后声音）" else "")
            // 解码方式确定后重新对齐倍速：软解要收回 1.5x；从软解切回硬解则恢复用户选的档
            // （用户上次可能停在 2x，硬解能扛住）。
            val target = effectiveSpeed()
            if (target != lastAppliedSpeed) {
                val capped = softDecoding && SPEEDS[speedIndex] > SOFT_DECODE_MAX_SPEED
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    applySpeed()
                    updateSpeedLabel()
                    // 自动识别软解后，清晰度文案也要立刻带出「（软解降档）」，
                    // 不能等用户下次打开菜单（BUG-137）
                    updateQualityLabel()
                    if (capped && !softSpeedCapNotified) {
                        softSpeedCapNotified = true
                        toast("本机使用软解，倍速最高 " + SOFT_DECODE_MAX_SPEED
                                + "x（再快画面会落后声音）")
                    }
                }
            }
        }

        /**
         * 画面渲染累计偏移。media3 的符号约定：**正值 = 帧提前**（距离目标呈现时间还有多久），
         * **负值 = 帧已迟到**（BUG-134，见 `VideoFrameReleaseControl` 的 earlyUs 注释）。
         * 只有负偏移的绝对值持续超过半秒，才是「画面落后声音」——用户报不同步时，
         * 这条与 [onDroppedVideoFrames] 一起判断是解码跟不上还是容器时间轴有问题。
         */
        override fun onVideoFrameProcessingOffset(
            eventTime: AnalyticsListener.EventTime,
            totalProcessingOffsetUs: Long,
            frameCount: Int
        ) {
            // 这个回调每渲染一帧就来一次（下面的限流只在打日志时生效），
            // 所以它天然就是「画面还在动」的心跳，见 [checkVideoStall]。
            lastVideoFrameAt = System.currentTimeMillis()
            if (totalProcessingOffsetUs > -500_000L) return // 落后不足半秒（正值=提前，直接忽略）
            val now = System.currentTimeMillis()
            if (now - lastDriftLogAt < 10_000L) return
            lastDriftLogAt = now
            AppLog.d("PlayerActivity", "画面落后声音 累计=" + (-totalProcessingOffsetUs / 1000)
                    + "ms 帧数=" + frameCount + " 软解=" + softDecoding + playbackTag())
        }

        override fun onDroppedVideoFrames(
            eventTime: AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long
        ) {
            val now = System.currentTimeMillis()
            if (now - lastDropLogAt < 5000L) return
            lastDropLogAt = now
            AppLog.d("PlayerActivity", "丢帧 dropped=" + droppedFrames
                    + " elapsed=" + elapsedMs + "ms 软解=" + softDecoding + playbackTag())
        }
    }

    /** 是否解码器类失败（初始化/查询/解码），可由「切软解」尝试救回。 */
    private fun isDecodeFailure(error: PlaybackException): Boolean {
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED -> true
            else -> false
        }
    }

    /** 当前实际下发的片源是不是 HEVC（bytevc1/h265/hevc/hvc1）。 */
    private fun isHevcSource(): Boolean {
        val c = currentVariantCodec.lowercase()
        return c.contains("bytevc1") || c.contains("h265")
                || c.contains("hevc") || c.contains("hvc1")
    }

    /**
     * 持久化解码否决记账：只有 HEVC 片源才计。
     *
     * <p>H.264 失败与 HEVC 兼容性无关，计进去会误伤一台其实能硬解 HEVC 的机器。
     * 同一设备累计 [HevcVeto.HEVC_VETO_FAIL_THRESHOLD] 次后 [HevcVeto] 落盘，
     * 之后取流默认只要 H.264，进程重启/TTL 内都生效。
     * <p>软解自救的放行门槛（本函数与之无关，见 [softDecodeViable] /
     * [decideHevcSoftFailover]）：fix/hevc-lowmem-soft 在原「总内存 ≥3GB」之上
     * 补了低内存分级放行，原阈值保留在 [decideHevcSoftFailover] 的第③步。
     */
    private fun noteHevcDecodeFailure(reason: String) {
        if (!isHevcSource()) return
        try {
            HevcVeto.noteFailure(this, reason)
        } catch (e: Throwable) {
            AppLog.d("PlayerActivity", "HevcVeto.noteFailure 失败: " + (e.message ?: ""))
        }
    }
    /** 软解分级决策结果。[maxHeight] = 0 表示不额外限制。 */
    private class SoftDecodeDecision(
        val allow: Boolean,
        val tier: String,
        val ramMb: Long,
        val maxHeight: Int,
        val reason: String
    )

    /**
     * 软解分级决策（32 位低内存机型「只有 HEVC 片源」死路修复）。
     *
     * 旧策略「RAM < 3GB 一律禁止软解」把这类机器直接判死：硬解失败 →
     * 二级自愈排除 HEVC 重取流 → 服务端仍只下发 HEVC → 三级软解被守卫拦下 →
     * 只剩报错，连降级都没有。改为分级：
     *  - RAM ≥ 3GB：允许软解、不限高（原行为；线上 6560MB 的 DWIN-380P
     *    软解 1924p HEVC 能 READY）；
     *  - 2GB ≤ RAM < 3GB：允许软解，但强制 ≤720P（见 [softDecodeMaxHeight]）
     *    且软解时用低缓冲 LoadControl（见 [buildPlayer]）——32 位进程里整集缓冲
     *    与解码帧、下载/解密缓冲叠加，是低内存 OOM 的主要推手之一；
     *  - RAM < 2GB（含读不到内存 -1）：禁止自动软解（1994MB 的 VIDAA 电视
     *    软解 1080p 实测 OOM），但不再直接报错，改走
     *    [tryLowMemoryAlternatives]：先选 H.264 变体，再整体降到 ≤480P。
     *
     * 高分辨率软解自救是否值得尝试，只由这里判定；[SOFT_DECODE_TIERED_ENABLED]
     * 置 false 即整段回退到旧的「≥3GB」单阈值行为。
     */
    private fun computeSoftDecodeTier(): SoftDecodeDecision {
        val ram = try {
            DeviceInfo.totalMemoryMb()
        } catch (_: Throwable) {
            -1L
        }
        if (!SOFT_DECODE_TIERED_ENABLED) {
            val ok = ram >= SOFT_DECODE_RAM_HIGH_MB
            return SoftDecodeDecision(
                ok,
                if (ok) SOFT_DECODE_TIER_HIGH else SOFT_DECODE_TIER_LOW,
                ram, 0,
                if (ok) "tiered=off 内存充足" else "tiered=off 旧策略<3GB 一律拒绝"
            )
        }
        // 读不到总内存（-1）时保持旧策略的保守结论：不当作高内存机
        return when {
            ram >= SOFT_DECODE_RAM_HIGH_MB -> SoftDecodeDecision(
                true, SOFT_DECODE_TIER_HIGH, ram, 0, "内存充足，软解不限高"
            )
            ram >= SOFT_DECODE_RAM_MID_MB -> SoftDecodeDecision(
                true, SOFT_DECODE_TIER_MID, ram, SOFT_DECODE_MID_MAX_HEIGHT,
                "2~3GB 仅允许≤" + SOFT_DECODE_MID_MAX_HEIGHT + "p 软解 + 低缓冲"
            )
            ram > 0 -> SoftDecodeDecision(
                false, SOFT_DECODE_TIER_LOW, ram, 0,
                "<2GB 软解高清档会 OOM，改走 H.264 变体/降档"
            )
            else -> SoftDecodeDecision(
                false, SOFT_DECODE_TIER_LOW, ram, 0, "读不到总内存，按旧策略保守拒绝"
            )
        }
    }

    /**
     * 打印分级决策，真机取证用（[AppLog] 固定格式，便于 grep 统计）：
     * `HgSoftDecode decision=allow tier=mid ram=1928MB maxHeight=720 reason=...`
     * 同一决策只打一次；[event] 非空表示关键分支，强制打。
     */
    private fun logSoftDecodeDecision(event: String = "") {
        val d = softDecodeTier
        if (event.isEmpty() && d === softDecisionLogged) return
        softDecisionLogged = d
        AppLog.d("PlayerActivity", "HgSoftDecode decision=" + (if (d.allow) "allow" else "deny")
                + " tier=" + d.tier
                + " ram=" + (if (d.ramMb > 0) d.ramMb else "unknown") + "MB"
                + " maxHeight=" + d.maxHeight
                + " reason=" + d.reason
                + (if (event.isEmpty()) "" else " event=" + event))
    }

    /**
     * 是否允许软解（分级决策 allow；旧调用点语义不变）。
     *
     * 三级自愈里 HEVC 片源的「切软解」守卫另有 [decideHevcSoftFailover]
     * （fix/hevc-lowmem-soft 的低内存分级放行，开关 [HEVC_LOWMEM_SOFT_ENABLED]）；
     * 它的第③步仍然回落本函数，所以两条判定不是替代关系，而是「先分级、再回落」。
     */
    private fun softDecodeViable(): Boolean = softDecodeTier.allow

    /**
     * 当前软解状态下的像素高上限（0 = 不额外限制），并进 [maxVariantHeight]。
     * 中档强制 720；低档只对「用户手动开软解」生效，压到 480（自动软解已被拒绝）。
     */
    private fun softDecodeMaxHeight(): Int {
        if (!SOFT_DECODE_TIERED_ENABLED) return 0
        if (!decoderSoft && !softDecoding) return 0
        val d = softDecodeTier
        return if (d.allow) d.maxHeight else SOFT_DECODE_LOW_FALLBACK_HEIGHT
    }

    /**
     * 低内存档（RAM < 2GB）拒绝 HEVC 高清软解后的**可执行替代**（代价从低到高）：
     *  ① H.264 变体：否决 HEVC 后重取流（与二级自愈共用 NetClient.disableHevc
     *     运行期否决位，服务端变体排序会把 HEVC 排到最后）；
     *  ② 整体降到 ≤480P 再试（连 H.264 高清也放弃）；
     *  ③ 都没有才报「设备不支持该清晰度」。
     */
    private fun tryLowMemoryAlternatives(vid: String, decision: SoftDecodeDecision) {
        if (autoHevcSkipVid != vid) {
            autoHevcSkipVid = vid
            try {
                NetClient.disableHevc()
            } catch (e: Throwable) {
                AppLog.d("PlayerActivity", "disableHevc 失败: " + (e.message ?: ""))
            }
            AppLog.d("PlayerActivity", "HgSoftDecode fallback=avc vid=" + vid + "（已否决 HEVC，重取流）")
            currentEpisodeFailed = false
            replayCurrentEpisode()
            toast(getString(R.string.decoder_retry_avc))
            return
        }
        if (lowMemAltCapHeight == 0) {
            lowMemAltCapHeight = SOFT_DECODE_LOW_FALLBACK_HEIGHT
            AppLog.d("PlayerActivity", "HgSoftDecode fallback=p" + SOFT_DECODE_LOW_FALLBACK_HEIGHT
                    + " vid=" + vid + "（无可用 H.264，整体降档重试）")
            currentEpisodeFailed = false
            deleteAllCachedClearFiles(vid)
            replayCurrentEpisode()
            return
        }
        AppLog.e("PlayerActivity", "HgSoftDecode fallback=exhausted vid=" + vid
                + " ram=" + (if (decision.ramMb > 0) decision.ramMb else "unknown") + "MB", null)
        showError(getString(R.string.decoder_quality_unsupported), reason = "quality_unsupported")
    }

    /**
     * HEVC 软解自救的分级放行结论（供三级自愈与结构化日志使用）。
     *
     * @param allow 是否放行（允许切软解再试一次）
     * @param soft true=仅因「低内存机分级放行」而放行（日志 decision=allow-soft）
     * @param hw 本机是否有可用的 HEVC 硬解解码器
     * @param availMb 当前可用内存（MB，读不到为 -1）
     * @param reason 结构化日志原因码：hw-hevc / lowmem-soft / height<=480 /
     *               totalmem-3g / flag-off / height>720 / avail<=400mb / avail-unknown
     */
    private class HevcSoftDecision(
        val allow: Boolean,
        val soft: Boolean,
        val hw: Boolean,
        val availMb: Long,
        val reason: String
    )

    /**
     * HEVC「切软解自救」分级判定（2026-12-29 低内存机修复）。
     *
     * 旧逻辑（本文件原 628 行）：HEVC 且 >480p 时只认 [softDecodeViable]（总内存 ≥3GB），
     * 2GB 机器一律拒绝——硬解初始化失败 + 软解被拦 = 黑屏，且日志里解码器 0 次初始化
     * （MI PAD / Tegra K1 / 32 位包，线上 4 份日志）。
     *
     * 新顺序（严格按此顺序短路）：
     *  ① 本机有 HEVC 硬解解码器 → 放行（硬解优先；软解只是「硬解这条路失败后」的兜底）；
     *  ② 硬解不可用，但 [HEVC_LOWMEM_SOFT_ENABLED]、height ≤ [HEVC_LOWMEM_MAX_HEIGHT]、
     *     可用内存 > [HEVC_LOWMEM_MIN_FREE_MB] → 放行（软解，老机器也能播到 720p）；
     *  ③ 否则按旧逻辑：≤480p 或总内存 ≥3GB 放行，其余拒绝。
     *
     * 说明：height ≤0（元数据缺失）按「未知」处理，仍走 ②/③——原实现只在 >480p 时才
     * 进这道门，故 ≤480p 分支与旧行为等价，不会因本函数多拦一档。
     */
    private fun decideHevcSoftFailover(height: Int): HevcSoftDecision {
        val hw = hasHevcHardwareDecoder()
        val availMb = availableMemoryMb()
        // ① 硬解可用：放行（与旧逻辑一致，旧逻辑对硬解集也从不拦）
        if (hw) return HevcSoftDecision(true, false, hw, availMb, "hw-hevc")
        // ② 低内存分级：开关 + 高度封顶 + 可用内存余量（严格大于，留出页缓存/解码器上下文）
        if (HEVC_LOWMEM_SOFT_ENABLED
            && height <= HEVC_LOWMEM_MAX_HEIGHT
            && availMb > HEVC_LOWMEM_MIN_FREE_MB
        ) {
            return HevcSoftDecision(true, true, hw, availMb, "lowmem-soft")
        }
        // ③ 旧逻辑：低档位（≤480p）始终允许；总内存 ≥3GB 允许高分辨率软解
        if (height <= 480) return HevcSoftDecision(true, false, hw, availMb, "height<=480")
        if (softDecodeViable()) return HevcSoftDecision(true, false, hw, availMb, "totalmem-3g")
        val reason = when {
            !HEVC_LOWMEM_SOFT_ENABLED -> "flag-off"
            height > HEVC_LOWMEM_MAX_HEIGHT -> "height>" + HEVC_LOWMEM_MAX_HEIGHT
            availMb < 0 -> "avail-unknown"
            else -> "avail<=" + HEVC_LOWMEM_MIN_FREE_MB + "mb"
        }
        return HevcSoftDecision(false, false, hw, availMb, reason)
    }

    /**
     * 本机是否有可用的 HEVC 硬解解码器。
     *
     * 口径与 [NetClient.deviceSupportsHevc] 保持一致：MediaCodecList 里存在
     * `video/hevc`、非编码器、名字不含 google/software/sw./ffmpeg（即系统软解不算）的
     * 解码器；另外剔除 [HardwareRenderersFactory] 黑名单里「初始化后 native abort」的
     * 厂商解码器（选了它必崩，等于没有硬解）。
     * 结果缓存到 [hevcHwSupportCache]（MediaCodecList 查询实测 ~11ms，一次会话只查一次）。
     */
    private fun hasHevcHardwareDecoder(): Boolean {
        hevcHwSupportCache?.let { return it }
        var ok = false
        try {
            val infos = android.media.MediaCodecList(
                android.media.MediaCodecList.REGULAR_CODECS
            ).codecInfos
            for (info in infos) {
                if (info.isEncoder) continue
                val name = info.name.lowercase()
                if (name.contains("google") || name.contains("software")
                    || name.contains("sw.") || name.contains("ffmpeg")
                ) {
                    continue // 软解，不计入硬解能力
                }
                if (HardwareRenderersFactory.isKnownCrashing(name)) continue // 硬解工厂同样不选它
                if (info.supportedTypes.any { "video/hevc".equals(it, ignoreCase = true) }) {
                    ok = true
                    break
                }
            }
        } catch (e: Throwable) {
            ok = false
        }
        AppLog.d("PlayerActivity", "HEVC 硬解探测=" + ok)
        hevcHwSupportCache = ok
        return ok
    }

    /**
     * 当前可用内存（MB）。
     *
     * 用 ActivityManager.MemoryInfo.availMem（系统估算的「可分配 + 可回收」内存），
     * 比 /proc/meminfo 的 MemFree 更贴近解码器实际能拿到的量；读不到返回 -1，
     * 调用方按保守处理（不因「读不到」而放行）。
     * 之所以不扩 [DeviceInfo]：本次改动范围限定在 PlayerActivity.kt，且该口径只服务本判定。
     */
    private fun availableMemoryMb(): Long {
        return try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return -1L
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            if (mi.availMem > 0) mi.availMem / (1024L * 1024L) else -1L
        } catch (e: Throwable) {
            -1L
        }
    }

    /**
     * 是否属于「本地明文文件损坏/读取越界」类错误（可通过删缓存重下自愈）。
     * 只认 IO / 容器解析分支；解码器分支交给 describePlaybackError 报 H.265。
     */
    private fun isLocalFileCorruption(error: PlaybackException): Boolean {
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> true
            else -> false
        }
    }

    /** 播放错误 → 用户可读文案（不再把所有错误都甩锅给 H.265）。 */
    private fun describePlaybackError(error: PlaybackException): String {
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ->
                "当前设备可能不支持 H.265 解码（" + error.errorCodeName + "）"
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                "网络连接中断，请检查网络后重试（" + error.errorCodeName + "）"
            else -> "播放失败（" + error.errorCodeName + "）"
        }
    }

    /** 解除切集抑制（同时撤掉兜底任务）。 */
    private fun releaseSwitchGuard() {
        handler.removeCallbacks(switchGuardRunnable)
        switchingEpisode = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 播放页同样全屏沉浸：手机竖屏刷短剧时不留状态栏/导航栏
        UiScale.applyImmersive(this)
        setContentView(R.layout.activity_player)
        // 手机触摸端：菜单项/选集按钮降级为普通可点击，避免"第一次点击只聚焦、要再点一次"
        UiScale.softenTouchFocus(findViewById(android.R.id.content))
        // 手机端触控目标：44dp 菜单/选集按钮抬到 48dp（TV 不生效）
        UiScale.enforceTouchTargets(findViewById(android.R.id.content))

        // ===== 保活（用户反馈：看着看着自动进入屏保/电视待机）=====
        // HQQ1 Max 等低内存盒子（总内存 823MB）上，一旦屏保/待机把本 Activity
        // 切到后台，系统立即回收进程（日志证实 19:03:08→19:03:25 进程被杀重启）。
        // ① 窗口常亮 FLAG_KEEP_SCREEN_ON：播放期间系统屏保永不触发（治本）。
        //    该 Flag 只在本窗口前台有效，退出播放页/熄屏由系统自动失效，无需手动管理。
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        seriesId = intent.getStringExtra(EXTRA_SERIES_ID) ?: ""
        title = intent.getStringExtra(EXTRA_TITLE) ?: ""
        cover = intent.getStringExtra(EXTRA_COVER) ?: ""
        vidList = intent.getStringArrayListExtra(EXTRA_VID_LIST) ?: emptyList()
        epList = intent.getIntegerArrayListExtra(EXTRA_EP_LIST) ?: emptyList()
        currentPos = intent.getIntExtra(EXTRA_EPISODE_POS, 0)
            .coerceIn(0, (vidList.size - 1).coerceAtLeast(0))
        // 刷短剧模式：剧单由首页传入，剧集列表在 loadFeedSeries 里按 series_id 现拉
        val ids = intent.getStringArrayListExtra(EXTRA_FEED_IDS)
        if (ids != null && ids.isNotEmpty()) {
            feedIds = ids
            feedTitles = intent.getStringArrayListExtra(EXTRA_FEED_TITLES)
            feedCovers = intent.getStringArrayListExtra(EXTRA_FEED_COVERS)
            feedTags = intent.getStringArrayListExtra(EXTRA_FEED_TAGS)
                    ?.map { csv -> csv.split('|').filter { it.isNotBlank() } }
            feedIndex = intent.getIntExtra(EXTRA_FEED_INDEX, 0)
                .coerceIn(0, ids.size - 1)
            feedOffset = intent.getIntExtra(EXTRA_FEED_OFFSET, 0)
            feedSession = intent.getStringExtra(EXTRA_FEED_SESSION) ?: ""
            seriesId = ids[feedIndex]
            title = feedTitles?.getOrNull(feedIndex) ?: ""
            cover = feedCovers?.getOrNull(feedIndex) ?: ""
        }

        surfaceView = findViewById(R.id.video_surface)
        videoContainer = findViewById(R.id.video_container)
        topBar = findViewById(R.id.top_bar)
        controlBar = findViewById(R.id.control_bar)
        menuPanel = findViewById(R.id.menu_panel)
        seekBar = findViewById(R.id.seek_bar)
        episodeInfo = findViewById(R.id.episode_info)
        positionText = findViewById(R.id.position_text)
        durationText = findViewById(R.id.duration_text)
        toastHint = findViewById(R.id.toast_hint)
        menuFill = findViewById(R.id.menu_fill)
        menuRotate = findViewById(R.id.menu_rotate)
        menuQuality = findViewById(R.id.menu_quality)
        menuDanmaku = findViewById(R.id.menu_danmaku)
        menuDanmakuSize = findViewById(R.id.menu_danmaku_size)
        menuDanmakuArea = findViewById(R.id.menu_danmaku_area)
        menuSpeed = findViewById(R.id.menu_speed)
        menuEpisodes = findViewById(R.id.menu_episodes)
        menuDecoder = findViewById(R.id.menu_decoder)
        menuFavorite = findViewById(R.id.menu_favorite)
        menuDetail = findViewById(R.id.menu_detail)
        menuExit = findViewById(R.id.menu_exit)
        btnMenu = findViewById(R.id.btn_menu)
        btnMenuTop = findViewById(R.id.btn_menu_top)
        clockText = findViewById(R.id.clock_text)
        progress = findViewById(R.id.progress)
        errorPanel = findViewById(R.id.error_panel)
        errorText = findViewById(R.id.error_text)
        errorRetry = findViewById(R.id.btn_error_retry)
        errorRetry.setOnClickListener { retryPlayback() }
        danmakuView = findViewById(R.id.danmaku_view)

        epPickerRoot = findViewById(R.id.ep_picker_root)
        epPickerTitle = findViewById(R.id.ep_picker_title)
        epPickerRange = findViewById(R.id.ep_picker_range)
        epGrid = findViewById(R.id.ep_grid)
        epBtnClose = findViewById(R.id.ep_btn_close)
        epBtnJump = findViewById(R.id.ep_btn_jump)
        epBtnPrev = findViewById(R.id.ep_btn_prev)
        epBtnNext = findViewById(R.id.ep_btn_next)

        // 手机竖屏：560dp 选集面板会溢出屏宽，改满宽 + 16dp 边距（TV 保持 560dp 右浮）
        if (!UiScale.isTv(this)) {
            val epPanel = findViewById<View>(R.id.ep_picker_panel)
            val lp = epPanel.layoutParams as FrameLayout.LayoutParams
            lp.width = FrameLayout.LayoutParams.MATCH_PARENT
            val m = (16 * resources.displayMetrics.density).toInt()
            lp.marginStart = m
            lp.marginEnd = m
            epPanel.layoutParams = lp
            // 5 列 × 90dp 在 411dp 屏上会被裁掉两列，手机改 4 列等宽填充
            epGrid.columnCount = 4
        }

        // 读取持久化的画幅模式（默认「适应」= 保持比例）、倍速、弹幕开关
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        aspectMode = prefs.getInt(PREF_ASPECT, ASPECT_FIT)
            .coerceIn(0, ASPECT_MODES.size - 1)
        speedIndex = prefs.getInt(PREF_SPEED, 2).coerceIn(0, SPEEDS.size - 1)
        danmakuEnabled = prefs.getBoolean(PREF_DANMAKU, true)
        danmakuScaleIndex = prefs.getInt(PREF_DANMAKU_SCALE, 1)
            .coerceIn(0, DANMAKU_SCALES.size - 1)
        danmakuAreaIndex = prefs.getInt(PREF_DANMAKU_AREA, 1)
            .coerceIn(0, DANMAKU_AREAS.size - 1)
        decoderSoft = prefs.getBoolean(PREF_DECODER_SOFT, false)
        qualityIndex = prefs.getInt(PREF_QUALITY, QUALITY_AUTO)
            .coerceIn(0, QUALITY_MODES.size - 1)
        seekStepMs = prefs.getLong(PREF_SEEK_STEP, QUICK_SEEK_MS)
        autoNext = prefs.getBoolean(PREF_AUTO_NEXT, true)
        // 翻转：沿用上次在播放页选的横/竖屏（横版画幅短剧可直接以横屏进入）
        landscapeOn = prefs.getBoolean(PREF_LANDSCAPE, false)
        if (landscapeOn && !UiScale.isTv(this)) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }

        // 系统组件与 media3 冲突（YunOS 旧版 Guava，见 systemAudioLibraryBroken）：
        // 建播放器必崩，先给可读提示，别让用户看到闪退。
        // 系统库冲突（YunOS 旧版 Guava）原先在这里直接拒绝播放；但同机型上 HGTV 用
        // ExoPlayer 能正常播，说明这个「检测到缺方法」不等于「一定建不起来」。
        // 改为先尝试创建，真抛异常再给可读提示——避免把能播的机器误判成不能播。
        val sysRisk = systemAudioLibraryBroken()
        if (sysRisk) {
            AppLog.d("PlayerActivity", "检测到系统 Guava 缺少 buildOrThrow，先尝试创建播放器")
        }
        player = try {
            buildPlayer()
        } catch (t: Throwable) {
            AppLog.e("PlayerActivity", "创建播放器失败（系统库冲突=" + sysRisk + "）", t)
            showError("本机系统组件与播放器冲突，暂时无法播放。请把电视系统升级到最新版后重试",
                    reason = "player_init")
            return
        }
        player!!.setVideoSurfaceView(surfaceView)
        player!!.setVideoFrameMetadataListener(frameHeartbeat)
        player!!.setAudioAttributes(AudioAttributes.DEFAULT, /*handleAudioFocus=*/true)
        // ② 播放期间持有 CPU + Wi-Fi 唤醒锁：即便被系统熄屏/待机，缓冲与网络
        //    请求也不会因 CPU 挂起而中断，回前台可无缝续播（配合 FLAG_KEEP_SCREEN_ON，
        //    正常情况下根本不会走到这一步）。需 AndroidManifest 声明 WAKE_LOCK（已有）。
        try {
            player!!.setWakeMode(C.WAKE_MODE_NETWORK)
        } catch (e: Exception) {
            AppLog.d("PlayerActivity", "setWakeMode 失败: " + (e.message ?: ""))
        }
        player!!.addListener(playerListener)
        player!!.addAnalyticsListener(frameAnalytics)

        updateAspectLabel()
        updateRotateLabel()
        updateQualityLabel()
        updateSpeedLabel()
        updateDanmakuLabel()
        updateDecoderLabel()
        applyDanmakuVisibility()
        applyDanmakuScale()
        applyDanmakuArea()
        updateDanmakuSizeLabel()
        updateDanmakuAreaLabel()
        updateEpisodeInfo()
        bindControls()

        // 起播时不显示边栏（用户诉求：只有暂停或拖进度条才显示）。
        // 顶栏集信息仍会随「切集/暂停」出现，起播画面保持干净。
        topBar.visibility = View.GONE
        controlBar.visibility = View.GONE
        // 初始焦点交给隐形锚点：播放页不需要焦点导航，全部按键由 onKeyDown 处理。
        // 若不指定，TV 可能把焦点给到某个可聚焦控件（历史版本曾落在 SeekBar 上，
        // 导致左右键被 SeekBar 吃掉、快进快退失效）。
        findViewById<View>(R.id.focus_anchor).post {
            try { findViewById<View>(R.id.focus_anchor).requestFocus() } catch (_: Exception) {}
        }
        handler.post(progressRunnable)
        if (feedMode()) {
            // 刷短剧：进来直接开刷第一部第 1 集（先拉 detail 拿集列表再起播）
            toast(getString(R.string.feed_swipe_hint))
            loadFeedSeries(feedIndex, 0)
        } else {
            playCurrent()
        }
    }

    private fun bindControls() {
        menuFill.setOnClickListener { cycleAspect() }
        menuRotate.setOnClickListener { toggleRotate() }
        // 翻转只对手机有意义（电视固定横屏摆放），TV 端直接隐藏该项
        if (UiScale.isTv(this)) menuRotate.visibility = View.GONE
        menuQuality.setOnClickListener { cycleQuality() }
        menuDanmaku.setOnClickListener { toggleDanmaku() }
        menuDanmakuSize.setOnClickListener { cycleDanmakuSize() }
        menuDanmakuArea.setOnClickListener { cycleDanmakuArea() }
        menuSpeed.setOnClickListener { cycleSpeed() }
        menuEpisodes.setOnClickListener { openEpisodePicker() }
        menuDecoder.setOnClickListener { cycleDecoder() }
        menuFavorite.setOnClickListener { toggleFavoriteFromMenu() }
        menuDetail.setOnClickListener { openSeriesDetail() }
        menuExit.setOnClickListener { showExitDialog() }

        // 手机没有菜单键，用底部控制栏的「菜单」按钮代替（TV 仍走 KEYCODE_MENU）
        btnMenu.setOnClickListener { toggleMenu() }
        if (!UiScale.isTv(this)) btnMenu.visibility = View.VISIBLE
        // TV：顶栏右上角再给一个菜单入口。部分遥控器没有菜单键，这里用遥控器指针
        // 或触摸可直接点开，不必依赖 KEYCODE_MENU。
        btnMenuTop.setOnClickListener { toggleMenu() }
        if (UiScale.isTv(this)) btnMenuTop.visibility = View.VISIBLE

        epBtnClose.setOnClickListener { closeEpisodePicker() }
        epBtnJump.setOnClickListener { showJumpDialog() }
        epBtnPrev.setOnClickListener { switchEpGroup(-1) }
        epBtnNext.setOnClickListener { switchEpGroup(1) }

        // 手机端没有菜单键：菜单展开时点画面先收起菜单，其余情况维持点按暂停。
        // 判定抽到 [onSurfaceTap]：停滞自救第 4 级会换一块新的 SurfaceView，监听要能复用。
        surfaceView.setOnClickListener { onSurfaceTap() }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                // ⚠️ 拖动过程中**绝不下发 seekTo**。
                // 用户每挪一格进度条就触发一次 onProgressChanged，一次拖动可达几十次；
                // 每次 seekTo 都会 flush 解码器并重新从关键帧解码（HEVC 在老设备上单次
                // seek 就要几百毫秒）。几十次连发的结果就是：解码器/音频输出被反复重置，
                // 轻则卡死无响应，重则音频通道初始化失败 → 一直没声音。
                // 正确做法：拖动期间只更新本地预览文案，松手（onStopTrackingTouch）才 seek 一次。
                if (fromUser) {
                    val dur = player?.duration ?: 0L
                    if (dur > 0) {
                        seekBarPreviewMs = p.toLong() * dur / 1000
                        positionText.text = formatMs(seekBarPreviewMs)
                    }
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar) {
                tracking = true
                seekBarPreviewMs = 0L
                // 拖动进度条属于用户明确诉求的「要显示边栏」场景：主动亮出进度条
                showControls()
                // 拖动期间先暂停，避免「一边播一边被反复 seek」叠加解码压力；
                // 松手后再按播放状态恢复。
                wasPlayingBeforeSeek = player?.isPlaying == true
                player?.pause()
            }

            override fun onStopTrackingTouch(sb: SeekBar) {
                tracking = false
                val exo = player ?: return
                // 切集准备期：进度条上还是上一集的时间轴，对它 seek 没意义，
                // 而且 flush 解码器可能打断新集的 prepare。
                if (switchingEpisode) return
                val dur = exo.duration
                if (dur > 0) {
                    val target = seekBarPreviewMs.takeIf { it > 0 }
                            ?: (sb.progress.toLong() * dur / 1000)
                    // 用户手动拖动：作废待执行的续播 seek（READY 回调会覆盖用户刚拖的位置）
                    pendingResumeMs = 0L
                    val gen = playGen
                    skipSeekGroup(gen)
                    exo.seekTo(target)
                    // 弹幕重基准 + 落盘历史（用准确的 target，seekTo 后 currentPosition 可能还是旧值）
                    danmakuView.setPositionMs(target)
                    recordHistory(force = true)
                    if (wasPlayingBeforeSeek) exo.play()
                } else {
                    // duration 读不到（prepare 未完成）：不 seek，但要把暂停态还回去，
                    // 否则会出现「拖一下就没声/不动了」。
                    if (wasPlayingBeforeSeek) exo.play()
                }
                // 松手后：原本在播就继续播放并收起边栏，原本暂停就保持边栏可见。
                if (wasPlayingBeforeSeek) hideControlsNow() else showControls()
            }
        })
    }

    private fun playCurrent() {
        // 播放器创建被系统库冲突拦下时（见 systemAudioLibraryBroken），错误面板已展示，
        // 这里不再往下走，避免后续对空播放器的调用。
        if (player == null) return
        if (vidList.isEmpty()) {
            // 没有可播内容：提示而不是 finish()，避免用户看到"莫名其妙退回选集"
            releaseSwitchGuard()
            showError(getString(R.string.empty), reason = "empty_list")
            return
        }
        if (currentPos < 0 || currentPos >= vidList.size) {
            AppLog.d("PlayerActivity", "playCurrent 越界 pos=$currentPos size=${vidList.size}，忽略")
            releaseSwitchGuard()
            return
        }
        val vid = vidList[currentPos]

        // 取流归因：上一集若还挂着未打的总账（比如切集没走 onDestroy），先补打一条
        if (hgEpisodeActive) emitHgPlaySummary("end", "switch")
        hgEpisodeActive = true
        hgFirstFrameLogged = false
        hgPlayStartedAt = System.currentTimeMillis()
        hgFirstFrameMs = -1L
        App.netClient.hgSessionReset()

        // 取消上一次未完成的取流/解密请求，避免旧响应晚到覆盖新集
        playJob?.cancel()
        playGen++
        val gen = playGen

        // 起播前清掉上一集的失败标记
        currentEpisodeFailed = false
        streamingCurrent = false
        streamReady = false

        // 切集时处理在途的预加载任务：它下载的是「按旧的下一集算出的目标」，
        // 继续跑只会白抢带宽（且可能与本集写出同一个文件）。
        // 但自动连播是最常见时序——预取目标 = 下一集 = 马上要播的这一集，
        // 此时取消等于把这集已下载的部分全部丢弃、从头再下，转圈时间直接翻倍
        //（线上 VIDAA_TV 2.0.6：每集 2.7~3.4s 转圈、19 集 0 命中预取缓存）。
        // 目标就是本集时不取消，改为等它落盘后命中缓存（有上限，见 PREFETCH_ADOPT_WAIT_MS）。
        val adoptPrefetch = prefetchTargetVid == vid
        // 记住「被收养的到底是哪个预取任务」：等待与取消都必须绑定这个具体任务，
        // 不能看全局 prefetchRunning（QA BUG-123：预取本集失败后，500ms 轮询会另起
        // 一轮去预取别的集并把 prefetchRunning 重新置 true，届时等待方既分不清
        // 「等的那一集已出结果」，超时时的取消还会把新一轮的正常预取一起杀掉）。
        val adoptedJob = if (adoptPrefetch) prefetchJob else null
        // 预取目标若仍在新位置的「未来」里（第 N+1 / N+2 集），就别取消：
        // 换集时把已下了一半的任务掐掉，等于下次从头再下，命中率被白白拉低。
        val targetStillAhead = run {
            val tv = prefetchTargetVid ?: return@run false
            val ti = vidList.indexOf(tv)
            ti > 0 && ti > currentPos
        }
        if (adoptPrefetch) {
            AppLog.d("PlayerActivity", "本集正在预取中，等它落盘 vid=$vid")
        } else if (targetStillAhead) {
            AppLog.d("PlayerActivity", "预取目标仍在后续窗口，保留不取消 vid=" + prefetchTargetVid)
        } else {
            prefetchJob?.cancel()
            prefetchJob = null
        }

        // 切集/起播时清空弹幕缓存与画幅元数据（下一集可能横竖屏不同）
        resetDanmakuChain(0L, clearView = true)
        tkhdWidth = 0; tkhdHeight = 0; tkhdRotation = 0
        videoWidth = 0; videoHeight = 0
        resumedThisEpisode = false
        pendingResumeMs = 0L
        // 本集实际档位未知（缓存命中时拿不到 videoModel 的 height，菜单文案取「未知」）
        currentVariantHeight = 0
        currentVariantCodec = ""
        firstFrameRendered = false
        av1SoftRetried = false
        availableHeights = emptySet()
        // 新一集 = 新的停滞判定上下文：基准与自救计数全部清零
        stallRecoveries = 0
        stallRebuilds = 0
        lastVideoFrameAt = 0L
        stallSamplePos = 0L
        stallSampleAt = 0L
        stallFrameConfirm = 0
        stallQuietUntil = 0L
        videoPipelineRebuiltAt = 0L
        // 自救阶梯按「集」清零，而不是按「每次 playCurrent」：自救动作自己就会
        // rebuildPlayer→playCurrent，若在这里无脑清零，梯队在「降档→重建→又被判停滞→
        // 再降档」里原地循环，等价于 8 连救那个 bug 的另一种形态。
        if (stallLadderVid != vid) {
            stallLadderVid = vid
            stallLadderStep = 0
            stallSurfaceSwapped = false
            stallGaveUp = false
        }

        updateEpisodeInfo()
        // 无感切集：不立刻弹转圈，延迟 400ms 仍没出画面再显示（见 scheduleLoading）。
        // 缓存命中时解码器初始化常要 0.6~1s，400ms 阈值会让每次换集都闪一下转圈；
        // 命中缓存给更长的宽限，真正在下载时才用短延迟（那才是用户需要反馈的时候）。
        val cachedNow = findCachedClearFile(vid) != null
        scheduleLoading(if (cachedNow) LOADING_SHOW_DELAY_CACHED_MS else LOADING_SHOW_DELAY_MS)
        errorPanel.visibility = View.GONE

        // 挂兜底：无论 STATE_READY / onPlayerError 谁先到（或都没到），
        // 到点都强制解除切集抑制，保证上下键永不被锁死。
        handler.removeCallbacks(switchGuardRunnable)
        handler.postDelayed(switchGuardRunnable, SWITCH_GUARD_MS)

        playJob = scope.launch {
            try {
                // 预加载命中：本地已有明文 mp4，直接起播，跳过取流+下载+解密（消除切集卡顿）
                var cached = withContext(Dispatchers.IO) { findCachedClearFile(vid) }
                if (cached == null && adoptPrefetch) {
                    // 在途预取的目标就是本集：等它写完再播，比取消后从头下载快得多。
                    // 超时（预取卡在慢节点）则取消它走现场取流+下载，起播不能被无限拖住。
                    cached = waitForPrefetchFile(vid, adoptedJob)
                    if (cached == null && gen == playGen) {
                        AppLog.d("PlayerActivity", "等待预取超时，改为现场下载 vid=$vid")
                        // 只杀本集那一个任务；若它已收尾、prefetchJob 已被新一轮
                        // 预取（别的集）接管，则什么都不该取消
                        if (prefetchJob === adoptedJob) {
                            prefetchJob?.cancel()
                            prefetchJob = null
                        }
                    }
                }
                if (cached != null) {
                    if (gen != playGen) return@launch
                    AppLog.d("PlayerActivity", "命中预加载缓存 vid=$vid")
                    // 治本（线上 ChangHong「连播进下一集卡住」）：缓存命中让换流提前到了
                    // 上一集刚播完的几百 ms 内，这台 ROM 的旧解码器会话还没释放完，
                    // 立刻顶一个新的上去，播 6~14s 后整条播放链路楔死（无报错）。
                    // 对照证据：现场下载路径天然隔 4~5s、一次都没卡。这里把缓存路径的
                    // 间隔补到 [SWITCH_SETTLE_MS]（从切集起点起算，现场下载路径本来就
                    // 超过阈值，不再白等）。
                    val settledFor = System.currentTimeMillis() - switchStartedAt
                    if (switchingEpisode && settledFor in 0 until SWITCH_SETTLE_MS) {
                        delay(SWITCH_SETTLE_MS - settledFor)
                    }
                    withContext(Dispatchers.IO) { parseTkhd(cached) }
                    if (gen != playGen) return@launch
                    streamingCurrent = false
                    streamEncrypted = false
                    streamCencKey = null
                    startPlayback(Uri.fromFile(cached))
                    return@launch
                }
                // 首播降档决策：AUTO + 无缓存 + 本集未降过 → 先 720P 起播。
                // ⚠️ 必须在 limit 计算之前：旧实现先算 limit 再设 startupCapHeight，首次取流
                // 用的还是无限档（日志实证「上限=0P 选中=1080P size=12~15MB」），降档从未生效，
                // 起播白等 1.7~2.8s。720P 单集约 5~6MB，下载耗时约减半。
                if (!startupCapped && qualityIndex == QUALITY_AUTO
                        && findCachedClearFile(vidList.getOrNull(currentPos) ?: "") == null) {
                    startupCapHeight = STARTUP_CAP_HEIGHT
                }
                val limit = maxVariantHeight()
                if (softCapActive()) {
                    AppLog.d("PlayerActivity", "软解降档：取流上限="
                            + (if (limit > 0) limit.toString() + "P" else "不限")
                            + " 依据=" + (if (decoderSoft) "手动软解" else "本集解码器为软解")
                            + " vid=" + vid)
                }
                // 分级决策取证：内存档位直接决定「能不能软解 / 软解到多少 P」，
                // 每集起播打一条（同一决策只打一次，见 logSoftDecodeDecision）。
                logSoftDecodeDecision()
                if (softDecodeMaxHeight() > 0 || lowMemAltCapHeight > 0) {
                    AppLog.d("PlayerActivity", "HgSoftDecode 取流上限="
                            + (if (limit > 0) limit.toString() + "P" else "不限")
                            + " tier=" + softDecodeTier.tier
                            + " vid=" + vid)
                }
                val video = withContext(Dispatchers.IO) {
                    // 显式选档（非「自动」）时允许试本机探测判为不可用的编码：
                    // 有些 ROM 谎报/查询失败会把 1080P 电视判成「无 HEVC」，
                    // 只留 H.264 的 360 档，用户看到「锁 360、手动切没用」。
                    App.netClient.videoModel(vid, limit, qualityIndex != QUALITY_AUTO, detailSeriesId())
                }
                if (gen != playGen) return@launch
                // 记录服务端实际给出的档位（服务端可能没有所请求档，会回退到最接近的）
                currentVariantHeight = video.height
                currentVariantCodec = video.codec
                // 记录本集实际可用的清晰度集合：优先用服务端全档位（设备编码过滤前），
                // 这样即使本机探测误判「无 HEVC」，菜单里仍能看到 720/1080 并可手动切过去。
                availableHeights = video.allHeights.filter { it > 0 }.toSet()
                        .ifEmpty { video.variants.map { it.height }.filter { it > 0 }.toSet() }
                // 【检验环节2】本集服务端总档位（编码过滤前）+ 实际选中档。
                // 菜单按这里的档位展示；若为空说明服务端没给可播资源。
                AppLog.d("PlayerActivity", "【检验环节2】取流 vid=$vid 上限=" + limit
                        + "P 可用档=" + availableHeights.sortedDescending().joinToString("/") + "P"
                        + " 选中=" + video.height + "P codec=" + video.codec)
                // 明文片源：直接边下边播，起播只等首帧（不再等整集下载完）
                val streamUrl = streamUrlFor(video, vid)
                if (streamUrl != null) {
                    if (gen != playGen) return@launch
                    streamingCurrent = true
                    AppLog.d("PlayerActivity", "边下边播 vid=$vid 档位=" + video.height
                            + "P host=" + Uri.parse(streamUrl).host)
                    startPlayback(Uri.parse(streamUrl))
                    return@launch
                }
                val clearFile = withContext(Dispatchers.IO) { prepareClearFile(video) }
                if (gen != playGen) return@launch
                streamingCurrent = false
                streamEncrypted = false
                streamCencKey = null
                startPlayback(Uri.fromFile(clearFile))
            } catch (e: Throwable) {
                // ⚠️ 必须 catch Throwable 而非 Exception：内存紧张时解密/解码链路
                // 可能抛 OutOfMemoryError（属 Error 不属 Exception）。此前漏接导致
                // 整个协程崩掉、播放页异常退出。
                if (gen != playGen) return@launch
                // 切集/退出时协程被取消会抛 CancellationException（消息 "Job was cancelled"），
                // 属正常时序而非播放失败（线上日志噪音：起播失败 … | Job was cancelled）。
                if (e is java.util.concurrent.CancellationException) return@launch
                AppLog.e("PlayerActivity", "起播失败 vid=$vid", e)
                hideLoading()
                currentEpisodeFailed = true
                // 起播失败也必须解除切集抑制，否则之后所有 STATE_ENDED 都被忽略，
                // 用户按上下键切集将永远没有反应。
                releaseSwitchGuard()
                // 媒体 CDN 限流（HTTP 429）：暂停预加载，避免后台继续抢同一限流窗口；
                // 并给出「重试」按钮——旧实现直接硬报「视频下载或解密失败」，
                // 用户只能杀进程等限流窗口过去（MiTV-MFTR0 1.1.3 投诉）。
                var limited = false
                var cause: Throwable? = e
                while (cause != null) {
                    if (cause.message?.contains("HTTP 429") == true) { limited = true; break }
                    cause = cause.cause
                }
                if (limited) {
                    mediaCooldownUntil = System.currentTimeMillis() + PREFETCH_COOLDOWN_MS
                    mediaCooldownActive = true
                }
                // 身份被拒（自动换身份兜底全部失败）或限流时给出「重试」按钮，
                // 用户可直接重新播放，无需进入日志页。
                showError(
                        when {
                            limited -> "服务器繁忙，请稍后重试"
                            e.message == NetClient.DEVICE_IDENTITY_FAILED_MSG -> "未获取到播放地址，请稍后重试"
                            // 内存不足：不再把英文异常甩给用户（旧版线上出现
                            // “Failed to allocate a 27994450 byte allocation”）。
                            // 解密已改流式，这里主要兜软解/系统整体内存紧张。
                            isMemoryError(e) -> "设备内存不足，播放失败。请清理后台应用后重试，或切换到较低清晰度"
                            // DNS 解析失败别把 Java 原始异常甩给用户
                            e.message?.contains("无法解析主机") == true
                                    || e.message?.contains("UnknownHost") == true ->
                                "网络异常：域名解析失败，请检查电视的网络或 DNS 设置后重试"
                            else -> e.message ?: getString(R.string.load_failed)
                        },
                        canRetry = limited || e.message == NetClient.DEVICE_IDENTITY_FAILED_MSG,
                        reason = when {
                            limited -> "limited"
                            e.message == NetClient.DEVICE_IDENTITY_FAILED_MSG -> "identity"
                            isMemoryError(e) -> "memory"
                            e.message?.contains("无法解析主机") == true
                                    || e.message?.contains("UnknownHost") == true -> "dns"
                            else -> "start_fail"
                        })
            }
        }
    }

    /**
     * 当前清晰度上限（像素高），0 表示不限制。
     *
     * 「自动」沿用设备能力判定（低端设备压 720，见 [deviceCapHeight]）；
     * 其余档位取用户显式选择的上限。传给 [NetClient.videoModel] 后由服务端
     * 变体列表里挑「不超过上限的最优档」。
     *
     * **软解时自动降一档**（见 [softCapActive]）：软解喂不上帧是「音画不同步 / 画面卡顿」
     * 的主因（2026-11-02 Konka T963 线上日志：1080p HEVC 软解每 2~3 秒丢 50~80 帧），
     * 降一档可把解码像素量减半，是黑盒（无法换解码器）时唯一有效的对冲手段。
     * 硬解不受影响。
     */
    private fun maxVariantHeight(): Int {
        val base = normalMaxHeight()
        val soft = if (!softCapActive()) base else {
            // 自动档/原画没有显式上限：按 1080 为基准降一档到 720（不能拿「本集已取到的高度」
            // 当基准——那样降档上限会跟着结果浮动，兼容资源判定也会自相矛盾）。
            val from = if (base > 0) base else 1080
            softTierDown(from)
        }
        // 画面停滞自适应降档优先于其它上限（取更小者）
        var capped = if (stallCapHeight > 0 && (soft <= 0 || stallCapHeight < soft)) stallCapHeight else soft
        // 软解分级限高：RAM 2~3GB 强制 ≤720P，低内存档手动软解压到 480P（见 computeSoftDecodeTier）。
        // 只约束软解状态；硬解的显式清晰度不受影响。
        val tierCap = softDecodeMaxHeight()
        if (tierCap > 0 && (capped <= 0 || tierCap < capped)) capped = tierCap
        // 低内存替代②：H.264 高清也放不出来时整体降到 ≤480P 再试（见 tryLowMemoryAlternatives）
        if (lowMemAltCapHeight > 0 && (capped <= 0 || lowMemAltCapHeight < capped)) capped = lowMemAltCapHeight
        // 首播降档：临时压到 720P，等后台备好高档再切回（见 maybeStartStartupBoost）
        if (startupCapHeight > 0 && (capped <= 0 || startupCapHeight < capped)) return startupCapHeight
        return capped
    }

    /** 未经软解降档的常规上限，语义与旧版一致。 */
    private fun normalMaxHeight(): Int {
        val mode = QUALITY_MODES[qualityIndex]
        return if (mode.capHeight < 0) deviceCapHeight else mode.capHeight
    }

    /**
     * 是否需要按软解降档。**只对「自动」清晰度生效**：480/720/1080/原画都是用户
     * 显式选择，必须无条件尊重（线上 2.0.10 反馈：手动选 1080P 被软解降成 720，
     * 再调回 1080P 也没用，菜单还一直显示 600 多 P）。
     */
    private fun softCapActive(): Boolean =
        qualityIndex == QUALITY_AUTO && (decoderSoft || softDecoding)

    /** 软解降档幅度：1080→720、720→480，再低不降（480 以下已没有算力收益）。 */
    private fun softTierDown(height: Int): Int = when {
        height >= 1080 -> 720
        height >= 720 -> 480
        else -> height
    }

    /** 画面停滞降档的「下一档」：按服务端常见档位 1080→720→540→480→360 递降。 */
    private fun nextTierDown(height: Int): Int = when {
        height > 720 -> 720
        height > 540 -> 540
        height > 480 -> 480
        height > 360 -> 360
        else -> 0
    }

    /** 设备能力上限：运行期恒定，只判定一次（isLowEndDevice 会读 /proc/meminfo）。 */
    private val deviceCapHeight: Int by lazy {
        try {
            if (DeviceInfo.isLowEndDevice()) 720 else 0
        } catch (e: Throwable) {
            0
        }
    }

    /**
     * 明文缓存文件的档位标记。**文件名必须带档位**，否则切换清晰度后会误命中
     * 其它档位遗留的旧缓存——用户以为切了 1080P 实际仍在播 720P。
     */
    private fun cacheTag(): String {
        val mode = QUALITY_MODES[qualityIndex]
        val base = when (mode) {
            QualityMode.AUTO -> if (deviceCapHeight > 0) "auto720" else "auto"
            QualityMode.P480 -> "480"
            QualityMode.P720 -> "720"
            QualityMode.P1080 -> "1080"
            QualityMode.ORIGIN -> "full"
        }
        if (!softCapActive()) {
            // 软解分级限高 / 低内存替代降档同样改变实际码率：档位标记必须跟着变，
            // 否则同一「自动/显式档」会误命中更高码率的旧缓存（与软解降档同一原因）。
            val tierCap = softDecodeMaxHeight()
            val altCap = lowMemAltCapHeight
            val mark = when {
                altCap > 0 -> "a" + altCap
                tierCap > 0 -> "t" + tierCap
                else -> null
            }
            return if (mark != null) base + "_" + mark else base
        }
        // 软解降档后的文件与实际内容不一致时不能复用旧档缓存（否则降档形同虚设），
        // 标记里带上实际请求上限；AUTO 的基准随本集高度浮动，同样必须带数值。
        val cap = maxVariantHeight()
        return base + (if (cap > 0) "_" + cap + "s" else "s")
    }

    /** 明文缓存文件（路径含档位标记，切档后自然不复用旧档文件）。 */
    private fun clearFile(vid: String): File =
        File(cacheDir, "clear_" + vid + "_" + cacheTag() + ".mp4")

    /** 查找该 vid 已预加载的明文缓存文件（存在且非空才算命中）。 */
    private fun findCachedClearFile(vid: String): File? {
        return try {
            val f = clearFile(vid)
            if (f.exists() && f.length() > 1024) f else null
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 可边下边播的地址：仅**明文**变体直连 CDN；加密变体一律返回 null，
     * 直接走「整集下载 + 本地解密」（恢复 2.0.5 行为）。
     *
     * ⚠️ 2.0.7：加密变体不再尝试 ClearKey + MediaDrm 直连流播。QA 2.0.6 双包
     * 日志（docs/qa/applog-64bit.txt / applog-32bit.txt）证明必然失败：HG 加密
     * mp4 是 stbl 层 senc/saio/saiz 的逐样本 CENC（见 [CencMp4Parser]），而
     * media3 1.4.1 的 Mp4Extractor/AtomParsers 不解析这三个 box，TrackOutput
     * 拿不到任何样本 CryptoData → 无法逐样本解密；整样本 CTR 加密下首个视频
     * 样本前 4 字节的 NAL 长度前缀也是密文，readSample 抛 "Invalid NAL length"
     * → ERROR_CODE_PARSING_CONTAINER_MALFORMED（日志：15:02:45.840 起播 →
     * 46.179 解码器初始化成功 → 46.448 即 malformed）。于是每集必先「流播失败
     * → 回退 → 重新取流 → 整集下载」，白多 1~3s 起播，慢网下黑屏可达十几秒。
     * 未来升级 media3 且其支持 CENC sample-table 后，可在此重新放行加密变体
     * （届时 [streamEncrypted] 与 [startPlayback] 的 DRM 分支才会生效）。
     */
    private fun streamUrlFor(video: NetClient.VideoModel, vid: String): String? {
        if (streamFallbackKeys.contains(vid + "#" + cacheTag())) return null
        streamEncrypted = false
        streamCencKey = null
        val top = video.variants.firstOrNull()
        if (top != null) {
            // 加密变体直连流播在 media3 1.4.1 上必现 MALFORMED（见方法 KDoc），直接走下载
            if (top.encrypted) return null
            return top.urls.firstOrNull { it.startsWith("http") }
        }
        // 兼容旧结构：没有变体列表时看顶层字段
        if (video.encrypted) return null
        return video.urls.firstOrNull { it.startsWith("http") }
    }

    /**
     * 删除该 vid 的**所有档位**明文缓存（BUG-103）。
     * 解码失败自愈时必须全删：缓存里就是解不动的码流，留任何一个档位的旧文件，
     * 下次重试命中后又会在同一码流上失败。
     */
    private fun deleteAllCachedClearFiles(vid: String) {
        try {
            val prefix = "clear_" + vid + "_"
            cacheDir.listFiles()?.forEach { f ->
                if (f.name.startsWith(prefix) && f.name.endsWith(".mp4")) {
                    if (!f.delete()) AppLog.d("PlayerActivity", "缓存删除失败: " + f.name)
                }
            }
        } catch (e: Throwable) {
            AppLog.d("PlayerActivity", "删除解码失败缓存失败: " + (e.message ?: ""))
        }
    }

    /**
     * 流式下载 + 解密去封装：下载直接落盘（[CencMp4Downloader.downloadToFileWithRetry]），
     * 加密变体再逐样本解密重封装到 [out]（[CencMp4Remuxer.remuxToFile]）。
     *
     * 为什么必须流式：旧实现把整集（~28MB）读进 byte[]、重封装再分配一份等大数组，
     * 峰值 ≈ 2×文件大小，老电视/32 位进程直接 OOM（线上
     * `Failed to allocate a 27994450 byte allocation`）。现在峰值内存 = 最大单样本
     * （几百 KB）+ 64KB 缓冲，与文件大小无关。
     *
     * @param key null = 明文变体（下载完成即成品）；非 null = 加密变体（需解密重封装）
     * @return 明文 mp4 文件 [out]
     */
    private fun downloadAndPrepare(
        urls: List<String>, key: ByteArray?, vid: String, out: File, budgetMs: Long,
        prefetch: Boolean = false
    ): File {
        // 预取与起播可能同时处理同一个 vid（起播等预取超时后转现场下载，僵尸预取仍在跑）：
        // part 文件必须分名，否则后启动的一方会把对方正在写的文件截断重写。
        // 但仅按「预取/起播」分名仍不够——同一 vid 的两个主路径写入方也会并存
        //（播放入口被触发两次 → 两个 PlayerActivity 实例同时起播同一集，模拟器实测
        // 第 4 集即此场景）：共享同名时先完成方 finally 的 delete() 会把对方仍在写/
        // 待 remux 的文件删掉，对方 remux 抛 ENOENT，误报「视频下载或解密失败」。
        // 故每次调用取唯一名。
        val suffix = if (prefetch) ".pf.part" else ".part"
        val uniq = (System.nanoTime() ushr 6).toString(36) + "-" + Integer.toHexString(hashCode())
        val encFile = File(cacheDir, "enc_" + vid + "_" + cacheTag() + "_" + uniq + suffix)
        val tmpFile = File(cacheDir, "clear_" + vid + "_" + cacheTag() + ".remux." + uniq + suffix)
        // 成品已存在（另一写入方刚完成同一 vid 同一档位）：直接复用，避免重复下载
        // 整集抢带宽，也避免 rename 时把对方正在播放的文件换掉。
        if (out.exists() && out.length() > 0) return out
        try {
            CencMp4Downloader(HttpClientProvider.get())
                .downloadToFileWithRetry(urls, encFile, budgetMs)
            if (key != null) {
                // BUG-115：重封装结果必须先写临时文件，成功后才改名成明文缓存。
                // 直接写 out 时，中途任何异常（空隙不足、样本越界、磁盘满、进程被杀）
                // 都会留下半截 clear_*.mp4，下次起播被 findCachedClearFile 当成有效
                // 缓存直接播——表现为「这一集每次都失败」，连删缓存自愈都救不回来。
                try {
                    CencMp4Remuxer.remuxToFile(encFile, tmpFile, key)
                    // 「正在被播放器读取」检查放在 remux 之后、发布之前（QA BUG-126）：
                    // 只在下载前查挡不住 remux 这几百 ms——期间播放器可能刚好起播本集，
                    // rename 仍会把文件从在播句柄底下换掉。晚检查最多多花一次 remux。
                    if (prefetch && activeClearFile?.absolutePath == out.absolutePath) {
                        throw IllegalStateException("预取目标正被播放器使用: " + out.name)
                    }
                    out.delete()
                    if (!tmpFile.renameTo(out)) {
                        // 同一档位可能被另一个写入方（预取 / 重复起播）抢先产出：
                        // rename 落空后若 tmp 已不在、但 out 已就绪，说明对方已发布，直接复用；
                        // 否则才 copy（旧实现在这里直接 copyTo，对方删掉 tmp 时抛 ENOENT，
                        // 线上误报「视频下载或解密失败」）。
                        if (tmpFile.exists()) {
                            tmpFile.copyTo(out, overwrite = true)
                        } else if (!out.exists() || out.length() <= 0) {
                            throw IllegalStateException("重封装产物丢失: " + tmpFile.name)
                        }
                    }
                } finally {
                    tmpFile.delete()
                }
            } else {
                if (prefetch && activeClearFile?.absolutePath == out.absolutePath) {
                    throw IllegalStateException("预取目标正被播放器使用: " + out.name)
                }
                // 明文变体：下载件本身就是成品，直接改名成明文缓存
                out.delete()
                if (!encFile.renameTo(out)) {
                    encFile.copyTo(out, overwrite = true)
                }
            }
            return out
        } finally {
            encFile.delete()
        }
    }

    /** 下载 → 解密去封装（仅加密变体）→ 写本地明文 mp4，返回文件。运行在 IO 线程。 */
    /** 同集同档位的准备任务锁：避免起播与预加载并发做同一集的下载+解密。 */
    private val prepareLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /**
     * 准备本集明文文件（下载 + CENC 解密重封装）。
     *
     * 线上日志实证：一次起播里同一集同一档位会连续出现 3 次
     * `prepareClearFile 耗时≈1s`——起播链路与预加载链路并发做了同一件事，
     * 白白多花 2 秒、还互相抢带宽。这里按「vid + 档位」加单飞锁：
     * 先到者做，后到者等它做完后直接命中缓存返回。
     */
    private fun prepareClearFile(video: NetClient.VideoModel): File {
        val key = video.videoId + "|" + cacheTag()
        val lock = prepareLocks.getOrPut(key) { Any() }
        synchronized(lock) {
            try {
                val cached = findCachedClearFile(video.videoId)
                if (cached != null) {
                    AppLog.d("PlayerActivity", "prepareClearFile 命中缓存 vid=" + video.videoId)
                    return cached
                }
                return prepareClearFileLocked(video)
            } finally {
                prepareLocks.remove(key, lock)
            }
        }
    }

    private fun prepareClearFileLocked(video: NetClient.VideoModel): File {
        val variants = video.variants
        // R-01：起播总时间预算。变体逐个撞限流时最坏要转圈 5 分钟以上
        //（每变体退避约 22s × 3 个变体），用户只能干看着圈。预算内试完，
        // 超时即放弃剩余变体早报错——用户点重试比无望等待更有用。
        val budgetStart = System.currentTimeMillis()
        fun remainingBudget(): Long =
            STARTUP_MEDIA_BUDGET_MS - (System.currentTimeMillis() - budgetStart)
        // 保留最后一次底层异常（429/超时/重置），起播失败时用于判定限流并透传给用户
        var lastError: Exception? = null

        if (variants.isNotEmpty()) {
            for (v in variants) {
                if (remainingBudget() <= 0L) {
                    AppLog.d("PlayerActivity", "起播预算 " +
                            (STARTUP_MEDIA_BUDGET_MS / 1000) + "s 耗尽，放弃剩余变体 codec=" + v.codec)
                    break
                }
                // ⚠️ 明文变体（encrypted=false）必须直下，绝不能跳过。
                // 旧实现 `if (!v.encrypted) continue` 会把明文变体一律丢弃，
                // 只留加密变体去走 CENC 解密；而服务端并非所有片源都加密——
                // 线上 MiTV-MFTR0 日志里三个变体全是 `encrypted=false`，
                // 于是循环空转、必然抛「视频下载或解密失败」，用户完全看不了这一集。
                // 正确做法：明文直下写盘（无需密钥），加密才走 remux 解密。
                if (v.encrypted && v.cencKey == null) {
                    // 保持「跳过但不污染 lastError」的旧语义：无密钥的变体不算
                    // 可重试错误，不能覆盖前面真实撞到的 429（否则丢限流信号）。
                    AppLog.d("PlayerActivity", "加密变体无密钥，跳过 codec=" + v.codec)
                    continue
                }
                try {
                    val t0 = System.currentTimeMillis()
                    val file = clearFile(video.videoId)
                    downloadAndPrepare(
                        v.urls,
                        if (v.encrypted) v.cencKey else null,
                        video.videoId, file, remainingBudget())
                    parseTkhd(file)
                    AppLog.d("PlayerActivity", "prepareClearFile codec=" + v.codec
                            + " height=" + v.height + " encrypted=" + v.encrypted
                            + " size=" + file.length()
                            + " 耗时(ms)=" + (System.currentTimeMillis() - t0)
                            + " tkhd=" + tkhdWidth + "x" + tkhdHeight + " rot=" + tkhdRotation)
                    return file
                } catch (e: Throwable) {
                    // 协程取消必须透传：否则被取代的起播会继续去撞下一个变体
                    if (e is java.util.concurrent.CancellationException) throw e
                    // 保留「可重试」异常（429/5xx/瞬断）优先：变体1 撞 429、变体2
                    // 报 404 时若被 404 覆盖，上层看不出限流，既不给冷却也不给重试
                    // 按钮（QA BUG-003）。
                    // ⚠️ 必须接 Throwable 而非 Exception：低配机 remux/下载会抛
                    // OutOfMemoryError（属 Error），旧实现漏接会直接中断整个变体循环，
                    // 连「哪个变体、哪一步失败」都记不下来（线上只余外层一条无栈报错）。
                    val ex = e as? Exception ?: Exception(e)
                    if (lastError == null || (e is Exception && isRetryableMediaError(e))) {
                        lastError = ex
                    }
                    AppLog.e("PlayerActivity", "变体下载/解密失败 codec=" + v.codec
                            + " encrypted=" + v.encrypted, e)
                    // 内存类失败：回收一轮再试下一个变体（32 位老电视常能腾出空间）
                    if (isMemoryError(e)) System.gc()
                }
            }
        } else {
            // 向后兼容：variants 为空时退回 urls + cencKey
            try {
                val file = clearFile(video.videoId)
                downloadAndPrepare(
                    video.urls,
                    if (video.encrypted) video.cencKey else null,
                    video.videoId, file, remainingBudget())
                parseTkhd(file)
                return file
            } catch (e: Throwable) {
                if (e is java.util.concurrent.CancellationException) throw e
                val ex = e as? Exception ?: Exception(e)
                if (lastError == null || (e is Exception && isRetryableMediaError(e))) lastError = ex
                AppLog.e("PlayerActivity", "下载/解密失败", e)
            }
        }
        // 带上 cause：起播失败处理靠 cause 链里的「HTTP 429」判定媒体限流
        throw Exception("视频下载或解密失败", lastError)
    }

    /** 是否内存不足类失败：OutOfMemoryError，或 ART 报的分配失败异常。 */
    private fun isMemoryError(e: Throwable): Boolean {
        var cause: Throwable? = e
        while (cause != null) {
            if (cause is OutOfMemoryError) return true
            val m = cause.message ?: ""
            if (m.contains("Failed to allocate", ignoreCase = true)
                || m.contains("OutOfMemory", ignoreCase = true)
                || m.contains("out of memory", ignoreCase = true)) return true
            cause = cause.cause
        }
        return false
    }

    /** 当前还能再分配的 Java 堆字节数（max - 已用）。 */
    private fun freeHeapBytes(): Long {
        val rt = Runtime.getRuntime()
        return rt.maxMemory() - rt.totalMemory() + rt.freeMemory()
    }

    /**
     * 系统自带的旧版 Guava 是否会盖掉 App 内的新版。
     *
     * 典型机型：Tmall MagicBox（YunOS，Android 5.1）——`/system/framework/libyunosfw.jar`
     * 里有一份旧 Guava，BootClassLoader 优先于 App 的 PathClassLoader，于是 media3 1.4.1
     * 的 `AudioCapabilities.<clinit>` 调用 Guava 31 才有的 `ImmutableMap.Builder.buildOrThrow()`
     * 时抛 `NoSuchMethodError`，进程在起播瞬间直接崩（线上日志堆栈指向
     * AudioCapabilities.java:89 → DefaultRenderersFactory.buildAudioSink）。
     *
     * 这是系统库冲突，App 覆盖不了，只能在建播放器之前识别并给可读提示。
     * 探测方式：按运行时类加载顺序解析该类，看有没有 buildOrThrow（有 = 正常）。
     */
    private fun systemAudioLibraryBroken(): Boolean = try {
        Class.forName("com.google.common.collect.ImmutableMap\$Builder").getMethod("buildOrThrow")
        false
    } catch (e: NoSuchMethodException) {
        true
    } catch (e: Throwable) {
        false
    }

    /** 媒体下载异常是否属瞬态可重试（429/5xx/网络瞬断）；403/404 等永久错误不算。 */
    private fun isRetryableMediaError(e: Exception): Boolean {
        val m = e.message ?: return true
        if (!m.startsWith("HG媒体下载 HTTP ")) return true
        val code = m.removePrefix("HG媒体下载 HTTP ")
        return code == "429" || code.startsWith("5")
    }

    /**
     * 从解密后的 mp4 解析 tkhd 显示宽高与旋转角（用于竖屏画幅适配）。
     * 只读文件头部（moov 通常在前 256KB 内），不整文件载入内存（单集约 10MB）。
     */
    private fun parseTkhd(clear: File) {
        try {
            val head = ByteArray(MOOV_PROBE_BYTES)
            // read() 单次可能不满读（moov 需 ~104KB），循环读满
            var read = 0
            RandomAccessFile(clear, "r").use { r ->
                while (read < head.size) {
                    val n = r.read(head, read, head.size - read)
                    if (n < 0) break
                    read += n
                }
            }
            if (read <= 0) return
            val top = CencMp4Parser.parse(head, 0, read)
            for (trak in CencMp4Parser.findRecursive(top, "trak")) {
                val g = CencMp4Parser.displayGeometry(head, trak)
                // 只取视频轨（宽高非 0 的那条；音频轨宽高为 0）
                if (g.width > 0 && g.height > 0) {
                    tkhdWidth = g.width
                    tkhdHeight = g.height
                    tkhdRotation = g.rotation
                    // BUG-103：缓存命中路径拿不到 videoModel 的档位元数据（直接
                    // startPlayback），HEVC 软解守卫会因 codec=""、height=0 空转，
                    // 1.8GB 电视的缓存一旦是 HEVC 1080p 就会白切软解 OOM。
                    // 这里从明文 mp4 的 stsd/tkhd 回填；只在「未知」时回填，
                    // 绝不覆盖 videoModel 给出的权威档位。
                    if (currentVariantCodec.isEmpty()) {
                        currentVariantCodec = codecAliasOf(CencMp4Parser.videoSampleCodec(head, trak))
                    }
                    if (currentVariantHeight <= 0) {
                        currentVariantHeight = maxOf(g.width, g.height)
                    }
                    return
                }
            }
        } catch (e: Exception) {
            AppLog.d("PlayerActivity", "tkhd 解析失败: " + (e.message ?: ""))
        }
    }

    /** stsd fourcc → 业务侧 codec 别名（与 NetClient 的 codec_type 对齐，供 HEVC 守卫判断）。 */
    private fun codecAliasOf(fourcc: String): String = when (fourcc) {
        "hvc1", "hev1", "encv", "bvc1" -> "bytevc1"
        "avc1", "avc3" -> "h264"
        else -> fourcc
    }

    /**
     * 交给播放器一个内容源：本地明文缓存文件（file://）或 CDN 直连（http/https）。
     * 直连即「边下边播」，由 [HgDataSourceFactory] 提供带签名头的流式数据源。
     */
    private fun startPlayback(source: Uri) {
        val p = player
        if (p == null) {
            // Activity 已销毁：解除抑制并按失败处理，避免标记泄漏
            releaseSwitchGuard()
            return
        }
        // 播放器上挂的内容已是本集（此后 recordHistory 才会写本集进度）
        loadedPos = currentPos
        // 记录播放器正在读的本地明文缓存：预取发布成品时据此避让，防止覆盖在播文件
        activeClearFile = if (source.scheme == "file") source.path?.let { File(it) } else null
        val cencKey = streamCencKey
        if (streamingCurrent && streamEncrypted && cencKey != null) {
            // ⚠️ 当前不可达（2.0.7 起 [streamUrlFor] 对加密变体一律返回 null，
            // streamEncrypted 恒为 false）：media3 1.4.1 的 Mp4Extractor 不支持
            // stbl 层 senc/saio/saiz 的逐样本 CENC，加密源直连必现
            // ERROR_CODE_PARSING_CONTAINER_MALFORMED（详见 [streamUrlFor] 注释）。
            // 保留此分支：升级 media3 并在 [streamUrlFor] 重新放行加密变体后即可启用，
            // 届时还需在 onPlayerError 里保留「首帧前失败回退整集下载」的兜底。
            val item = MediaItem.Builder()
                .setUri(source)
                .setDrmConfiguration(
                    MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID)
                        .setForceSessionsForAudioAndVideoTracks(true)
                        .build()
                )
                .build()
            val mediaSource = ProgressiveMediaSource.Factory(HgDataSourceFactory())
                .setDrmSessionManagerProvider {
                    DefaultDrmSessionManager.Builder()
                        .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                        .build(ClearKeyDrmCallback(cencKey))
                }
                .createMediaSource(item)
            p.setMediaSource(mediaSource)
        } else {
            p.setMediaItem(MediaItem.fromUri(source))
        }
        p.prepare()
        applySpeed()

        // 续播：只在「本集尚未续播过」时计算一次待续播位置，真正的 seek 放到
        // STATE_READY（duration 已知）里做——见 applyPendingResume()。
        if (!resumedThisEpisode) {
            resumedThisEpisode = true
            pendingResumeMs = try {
                App.watchHistory.positionOf(seriesId, currentEpisode())
            } catch (_: Exception) {
                0L
            }
        }

        // 关键：起播过程中若已切到后台（用户按了主页），不能 auto-play，否则会
        // 在后台出声——这正是用户反馈的「返回后还有声音」。等回前台再续播。
        if (isVisibleNow()) {
            p.playWhenReady = true
            shouldBePlaying = true
        } else {
            p.playWhenReady = false
            shouldBePlaying = false
        }

        // loading 兜底：正常由首帧 / STATE_READY 隐藏；这里再挂一个上限，
        // 防止个别 ROM 不回调 onRenderedFirstFrame 导致转圈不停。
        // 注意不在这里直接隐藏：解码器初始化完不等于出画面，早收会先看到黑屏。
        handler.removeCallbacks(hideLoadingRunnable)
        handler.postDelayed(hideLoadingRunnable, FIRST_FRAME_HIDE_MS)
        recordHistory(force = true)
        // 注意：switchingEpisode 由 playerListener 在收到 STATE_READY 时复位，
        // 覆盖到解码器初始化完成那一刻（比在这里复位更安全）。
    }

    /**
     * STATE_READY 回调里执行待续播 seek。
     *
     * 此时 duration 已可信，可安全判断上界：上次位置若已接近片尾（说明这集其实
     * 已经看完，只是历史里留了个片尾位置），则从头播——否则 seek 过去会立刻
     * STATE_ENDED 并被误判为「播完」而自动跳下一集。
     */
    private fun applyPendingResume() {
        val p = player ?: return
        val saved = pendingResumeMs
        pendingResumeMs = 0L
        if (saved <= RESUME_MIN_MS) return
        val dur = p.duration
        // ⚠️ 片尾判定要用「续播余量」而非「播完容差」：END_TOLERANCE_MS 只有 1.5s，
        // 意味着上次停在「距片尾 4 秒」处仍会续播——可用户刚进去还没来得及看，
        // 4 秒后 STATE_ENDED 就触发自动跳下一集，观感仍是"点进去就跳集"。
        // 短剧单集普遍只有 1~2 分钟，用 15 秒（或时长的 10%，取小）作余量：
        // 剩余不足这么多就认为这集其实已看完，直接从头播。
        val margin = minOf(RESUME_TAIL_MARGIN_MS, dur / 10).coerceAtLeast(END_TOLERANCE_MS)
        if (dur > 0 && saved >= dur - margin) {
            AppLog.d("PlayerActivity", "上次位置接近片尾，从头播 saved=$saved dur=$dur margin=$margin")
            try { p.seekTo(0L) } catch (_: Exception) {}
            return
        }
        try {
            p.seekTo(saved)
        } catch (_: Exception) {
            return
        }
        AppLog.d("PlayerActivity", "续播命中 ep=${currentEpisode()} pos=${saved}ms")
        toast(getString(R.string.resume_hint, currentEpisode().toString(), formatMs(saved)))
    }

    /** Activity 是否处于可见（已开始）状态；onStop 之前视为可见。 */
    private fun isVisibleNow(): Boolean {
        return try {
            lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        } catch (_: Exception) {
            true
        }
    }

    private fun togglePlayPause() {
        // 切集准备期：播放器里挂的还是上一集，此时"继续"会把旧集的声音放出来
        if (switchingEpisode) return
        val p = player ?: return
        if (p.isPlaying) p.pause() else p.play()
        recordHistory(force = true)
        // 暂停才显示边栏；恢复播放交给 onIsPlayingChanged 收起。
        if (!p.isPlaying) showControls()
    }

    /** 循环切换画幅模式并持久化。 */
    private fun cycleAspect() {
        aspectMode = (aspectMode + 1) % ASPECT_MODES.size
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt(PREF_ASPECT, aspectMode).apply()
        updateAspectLabel()
        applyAspectRatio()
        toast(getString(R.string.menu_fill) + "：" + getString(ASPECT_MODES[aspectMode].labelRes))
    }

    /** 更新画幅菜单文案为「画面填充：模式名」。 */
    private fun updateAspectLabel() {
        menuFill.text = getString(R.string.menu_fill) + "：" + getString(ASPECT_MODES[aspectMode].labelRes)
    }

    /**
     * 切换横/竖屏（手机专用）：大部分短剧是竖屏，但横版画幅的片子需要横屏看。
     * manifest 已声明 orientation|screenSize 不重建 Activity，切方向不会打断播放。
     * 选择落盘，下次进播放页沿用；退出后仍是用户上次选的形态。
     */
    private fun toggleRotate() {
        landscapeOn = !landscapeOn
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_LANDSCAPE, landscapeOn).apply()
        requestedOrientation = if (landscapeOn)
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        updateRotateLabel()
        toast(getString(R.string.menu_rotate) + "：" +
                getString(if (landscapeOn) R.string.rotate_landscape else R.string.rotate_portrait))
    }

    /** 更新翻转菜单文案为「翻转：当前形态」。 */
    private fun updateRotateLabel() {
        menuRotate.text = getString(R.string.menu_rotate) + "：" +
                getString(if (landscapeOn) R.string.rotate_landscape else R.string.rotate_portrait)
    }

    /**
     * 循环切换清晰度档位：自动 → 480P → 720P → 1080P → 原画 → 自动。
     *
     * D-02：只在「本集实际可用」的档位间循环（见 [availableQualityIndices]），
     * 服务端没有的档位不再出现在循环里——旧实现五个档全转一遍，选到不存在
     * 的档只会被服务端回落，用户以为切上了实际没变。
     *
     * 切档后**当前集必须重新取流**：清晰度是在取流阶段（videoModel 的变体过滤）
     * 决定的，仅改内存字段不会影响已下载的明文缓存，所以先清掉本集旧档缓存再起播。
     */
    private fun cycleQuality() {
        val avail = availableQualityIndices()
        val cur = avail.indexOf(qualityIndex)
        // 当前档不在可用列表（比如上一集持久化的档位本集没有）时回退到「自动」
        qualityIndex = if (cur >= 0) avail[(cur + 1) % avail.size] else avail[0]
        // 用户手动切档 = 明确表达偏好：清掉停滞自适应降档的上限，重新按所选档来
        stallCapHeight = 0
        // 【检验环节2】切档时记录可用档位与新选中档（排查「切完没反应/缺档」）
        AppLog.d("PlayerActivity", "【检验环节2】切档 可用下标=" + avail
                + " → 新档下标=" + qualityIndex
                + " 上限=" + QUALITY_MODES[qualityIndex].capHeight + "P")
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt(PREF_QUALITY, qualityIndex).apply()
        updateQualityLabel()
        val label = getString(QUALITY_MODES[qualityIndex].labelRes)
        toast(getString(R.string.quality_switched, label))
        pendingQualityHint = true
        // D-04：只清当前集的旧档缓存。旧实现 cleanupClearFiles(keep=null) 会把
        // 预加载窗口里其他集已下载好的缓存一并删光——切清晰度只影响当前集，
        // 其他集的缓存按「新档位下载新文件」共存即可（文件名带档位，互不误命中），
        // 切回去时旧档缓存仍然命中，不用重新下载。
        clearVidCacheFiles(vidList.getOrNull(currentPos))
        replayCurrentEpisode()
    }

    /**
     * 当前剧集可用的清晰度档位下标（D-02：只显示可用清晰度）。
     *
     * 「自动」恒可用；480/720/1080 只有当本集变体里存在不超过该上限的档
     * （选了才真的有对应档可下）才出现；「原画」只要本集有可用档就出现。
     * 变体未知（命中本地缓存、还没取流）时不设限，避免菜单突然缺档。
     */
    private fun availableQualityIndices(): List<Int> {
        if (availableHeights.isEmpty()) return QUALITY_MODES.indices.toList()
        val out = ArrayList<Int>()
        for (i in QUALITY_MODES.indices) {
            when (val cap = QUALITY_MODES[i].capHeight) {
                -1, 0 -> out.add(i)  // 自动（按设备能力）/ 原画（不限制）恒可用
                else -> if (availableHeights.any { it in 1..cap }) out.add(i)
            }
        }
        // 兜底：极端情况（全集只有超限的高档）至少保底「自动」可转
        if (out.isEmpty()) out.add(QUALITY_AUTO)
        return out
    }

    /**
     * 本集实际取到的档位是否**高于**所选上限（HGTV 的「兼容资源」回落语义）。
     *
     * HGTV stream() 的选档规则是「取 ≤ 上限的最高档；若全部超限，就退到最低的一档」——
     * 退回来的那档仍然超过上限，所以 HGTV 在文案上标注「（兼容资源）」。
     * 例：设备无 1080P 硬解能力（上限 720）但本集最低只有 1080P 可播档 → 播 1080P
     * 并提示兼容资源，让用户知道这不是所选档位。
     */
    private fun isCompatFallback(): Boolean {
        if (currentVariantHeight <= 0) return false
        // 软解降档后按降档上限比较：请求 720 却只能给 1080 时，同样属于兼容资源
        val limit = maxVariantHeight()
        return limit in 1 until currentVariantHeight
    }

    /**
     * 菜单里「当前 xxP」用的数值：优先取播放器实际解码到的**画面短边**
     * （1080x1924 的竖屏片显示 1080P），拿不到再退回服务端选档值。
     *
     * 旧实现直接显示服务端下发的 height——竖屏短剧那是**长边**（1924/1282/642），
     * 线上 2.0.10 用户因此以为「被降到 600 多 P」（日志 n7ojgxmyn7：标记 642P，
     * 实际 tkhd=1080x1924，播的正是 1080P）。
     */
    private fun actualQualityHeight(): Int {
        if (videoWidth > 0 && videoHeight > 0) return minOf(videoWidth, videoHeight)
        return currentVariantHeight
    }

    /**
     * 取流归因：一集播放打一条总账 HgPlaySummary（字段口径见 docs/qa/32bit/applog-enrich.md）。
     * 三处打点：state=firstframe（首帧渲染即刻打）/ end（onDestroy、用户返回、切集前）/
     * fail（失败退出）。计数器只由 NetClient 在每轮取流时累加，这里只读，所以重复调用
     * 不会重复计数；hgEpisodeActive 闸门保证同一集不会打出两条「终结」总账。
     * firstFrameMs 未出首帧写 -1；codec 归一成 h264/h265/av1；resolution 写 "<N>P" 或 "-"。
     */
    private fun emitHgPlaySummary(state: String, reason: String = "-") {
        if (!hgEpisodeActive) return
        if (state == "firstframe") {
            // 首帧行打完本集还要继续播：只守卫这一行，不动 hgEpisodeActive
            if (hgFirstFrameLogged) return
            hgFirstFrameLogged = true
        } else {
            hgEpisodeActive = false
        }
        val height = actualQualityHeight()
        val line = App.netClient.hgPlaySummary(
            state,
            reason,
            hgFirstFrameMs,
            hgCodecLabel(currentVariantCodec),
            if (height > 0) "${height}P" else "-"
        )
        AppLog.d("HgPlaySummary", line)
    }

    private fun hgCodecLabel(codec: String?): String {
        val c = codec?.lowercase(Locale.ROOT) ?: return "-"
        return when {
            c.contains("hevc") || c.contains("265") -> "h265"
            c.contains("av01") || c.contains("av1") -> "av1"
            c.contains("264") -> "h264"
            else -> hgSafeCodec(c)
        }
    }

    private fun hgSafeCodec(codec: String): String {
        // 只留字母数字，避免任何奇怪字符进日志
        val sb = StringBuilder()
        for (ch in codec) if (ch.isLetterOrDigit()) sb.append(ch)
        val s = sb.toString()
        return if (s.isEmpty()) "-" else s.take(12)
    }

    private fun updateQualityLabel() {
        val label = getString(QUALITY_MODES[qualityIndex].labelRes)
        val soft = if (softCapActive()) "（软解降档）" else ""
        val actual = actualQualityHeight().let { if (it > 0) "（当前 " + it + "P）" else "" }
        menuQuality.text = getString(R.string.menu_quality) + "：" + label + soft + actual
    }

    /**
     * 切档后重播本集：保留播放位置，重新走取流+下载+解密。
     * 与 [rebuildPlayer] 的区别是不重建播放器（解码方式没变）。
     *
     * 位置接续走「先落盘历史、playCurrent 起播时按历史续播」这条现成链路——
     * playCurrent 会重置 resumedThisEpisode/pendingResumeMs，在这里提前赋值会被覆盖。
     */
    private fun replayCurrentEpisode() {
        recordHistory(force = true)
        releasePlayer()
        playCurrent()
    }

    /** 切档后首个 STATE_READY：提示一次实际生效档位（服务端可能无该档而回落）。 */
    private fun notifyQualityIfNeeded() {
        if (!pendingQualityHint) return
        pendingQualityHint = false
        val label = getString(QUALITY_MODES[qualityIndex].labelRes)
        // HGTV 同款「兼容资源」标注：服务端给的档比所选上限还高（全超限回落）时提示，
        // 避免用户以为切上了 1080P 实际播的是别的档。
        val compat = if (isCompatFallback()) "（兼容资源）" else ""
        val actual = actualQualityHeight().let { if (it > 0) it.toString() + "P" else "未知" }
        toast(getString(R.string.menu_quality) + " " + label + compat + " → 实际 " + actual)
        updateQualityLabel()
    }

    /**
     * 低内存软解用的 LoadControl：小缓冲 + 不回看缓冲（见 [SOFT_DECODE_LOW_BUFFER_MS]）。
     * 注意 ExoPlayer 没有「解码线程数」公开 API，线程数由系统解码器自己决定；
     * 这里能压的是「缓冲里的码流体积」，配合软解限高 720 一起降低峰值内存。
     */
    private fun lowMemoryLoadControl(): DefaultLoadControl =
        DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                SOFT_DECODE_LOW_BUFFER_MS,
                SOFT_DECODE_LOW_BUFFER_MAX_MS,
                SOFT_DECODE_LOW_BUFFER_FOR_PLAYBACK_MS,
                SOFT_DECODE_LOW_BUFFER_FOR_REBUFFER_MS
            )
            .setBackBuffer(0, false)
            .build()

    /**
     * 创建播放器。软解时用自定义 RenderersFactory 只保留 Audio/Video 软解码器；
     * 硬解时用系统默认（MediaCodec 优先，软解兜底）。
     */
    private fun buildPlayer(): ExoPlayer {
        // 【检验环节3】解码器工厂选择。真机排查「起播即黑/解码失败」时先看这条：
        // 硬解=MediaCodec 优先且剔除已知崩溃解码器；软解=SoftwareRenderersFactory。
        AppLog.d("PlayerActivity", "【检验环节3】创建播放器 模式="
                + if (decoderSoft) "软解" else "硬解(已剔除已知崩溃解码器)")
        val builder = ExoPlayer.Builder(this)
            // 内容源工厂：本地缓存走 FileDataSource，明文片源走 OkHttp 边下边播
            .setMediaSourceFactory(DefaultMediaSourceFactory(HgDataSourceFactory()))
            // 帧率适配：让显示刷新率跟随片源帧率（24/25/30fps），减少 60Hz 面板上的
            // 3:2 抖动感（观感就是「帧数不高」）。只在不引起闪屏的无缝模式下才切，
            // 老设备/不支持的系统会自动忽略，不会黑屏或闪 HDMI。
            .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS)
        if (decoderSoft) {
            builder.setRenderersFactory(SoftwareRenderersFactory(this))
            // 分级策略：<3GB 软解必须收小缓冲——默认整集缓冲 50s，与解码帧、
            // 下载/解密缓冲在 32 位进程地址空间里叠加，是低内存 OOM 的主要推手之一。
            // 总开关关闭时不改缓冲，严格保持旧行为。
            if (SOFT_DECODE_TIERED_ENABLED && softDecodeTier.tier != SOFT_DECODE_TIER_HIGH) {
                builder.setLoadControl(lowMemoryLoadControl())
                logSoftDecodeDecision("soft-buffer tier=" + softDecodeTier.tier)
            }
        } else {
            // 硬解：默认解码器优先 + 剔除已知会 SIGABRT 的厂商解码器
            // （MITV4 的 OMX.amlogic.hevc.decoder.awesome 初始化成功、约 1s 后
            // 在 ACodec::onOMXEvent 里 CHECK_EQ(getPortFormat) abort——native 崩，
            // setEnableDecoderFallback / onPlayerError 都拦不住，只能不选它）。
            logSafeDecoderCandidates()
            builder.setRenderersFactory(HardwareRenderersFactory(this))
        }
        return builder.build()
    }

    /**
     * 打印 HEVC 解码器候选与被剔除项（真机排查「为什么落到软解 / 还崩」时看这条）。
     * 查询失败不影响播放，直接跳过。
     */
    private fun logSafeDecoderCandidates() {
        try {
            // 解码器枚举要查 MediaCodecList（实测 11ms/次），重建播放器时不必重付
            val cached = hevcCandidatesCache
            val all = cached ?: androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT
                .getDecoderInfos("video/hevc", false, false).also { hevcCandidatesCache = it }
            val (safe, dropped) = HardwareRenderersFactory.filterSafe(all)
            AppLog.d("PlayerActivity", "HEVC 解码器候选="
                    + safe.joinToString { it.name }
                    + if (dropped.isEmpty()) "" else " 已剔除=" + dropped.joinToString())
        } catch (e: Throwable) {
            AppLog.d("PlayerActivity", "HEVC 解码器候选查询失败: " + (e.message ?: ""))
        }
    }

    /**
     * STATE_READY 后视频轨是否真的被选中。
     *
     * 参考 HGTV MainActivityPlayer：`if (!p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO))`
     * ——MP4 容器里只有音频轨时 ExoPlayer 照样进 READY，靠这个检查才能拦住
     * 「有声音没画面」的假播放。判定异常时按正常处理，不误伤正常播放。
     */
    private fun hasVideoTrack(): Boolean {
        return try {
            player?.currentTracks?.isTypeSelected(C.TRACK_TYPE_VIDEO) ?: false
        } catch (e: Throwable) {
            true
        }
    }

    /**
     * 本集只解出音频轨（无视频轨可解码）：停播并给出可读错误。
     *
     * HGTV stream() 同款语义——它的做法是抛「资源没有可解码的视频轨道」错误，
     * 而不是让用户对着黑屏听声音。不自动跳下一集：audio-only 往往是该集
     * 资源本身的问题，自动跳会连环踩坑；上下键切集仍然可用。
     */
    private fun onNoVideoTrack() {
        if (currentEpisodeFailed) return
        currentEpisodeFailed = true
        AppLog.d("PlayerActivity", "【检验环节4】STATE_READY 无视频轨（audio-only），快速失败")
        try { player?.stop() } catch (_: Exception) {}
        showError(getString(R.string.play_error_no_video_track), reason = "no_video_track")
    }

    /**
     * 【检验环节4】STATE_READY 成功路径：记录视频轨实际选中的解码器与输入格式。
     *
     * 真机排查「画面正常但想知道到底用的硬解还是软解、解的什么编码」看这条；
     * 若视频轨存在但 renderer 未启任何 decoder，说明回退后仍无可解码器。
     */
    private fun logReadyVideoTrack() {
        try {
            val tracks = player?.currentTracks ?: return
            val sb = StringBuilder("【检验环节4】READY 视频轨: ")
            var selected = false
            for (group in tracks.groups) {
                if (group.type != C.TRACK_TYPE_VIDEO) continue
                for (i in 0 until group.length) {
                    val f = group.getTrackFormat(i)
                    val sel = group.isTrackSelected(i)
                    if (sel) selected = true
                    sb.append("[")
                        .append(if (sel) "选中" else "备选")
                        .append(" ")
                        .append(f.sampleMimeType ?: "?")
                        .append(" ")
                        .append(f.width).append("x").append(f.height)
                        .append(if (f.codecs.isNullOrEmpty()) "" else " " + f.codecs)
                        .append("]")
                }
            }
            AppLog.d("PlayerActivity", if (selected) sb.toString() else sb.toString() + "（无选中轨！）")
        } catch (e: Throwable) {
            AppLog.d("PlayerActivity", "【检验环节4】视频轨日志失败: " + (e.message ?: ""))
        }
    }

    /**
     * AV1（bytevc2）片源在当前机型上可能「视频轨识别成功、解码器初始化成功，但一帧都
     * 渲染不出来」，表现为有声音的黑屏。线上 au20esnxau（TCL MT5879）实测：
     * 5 档全 bytevc2、READY 有 video/av01 轨、OMX.MS.AV1.Decoder 初始化成功，
     * 但几十秒都没有画面。
     * 这里做超时兜底：超过 [AV1_FIRST_FRAME_TIMEOUT_MS] 仍无首帧就暂停并明确提示换集，
     * 避免用户对着黑屏一直等（进度条还在走，看起来像正常播放）。
     */
    private fun armAv1FirstFrameWatch() {
        if (!currentVariantCodec.contains("bytevc2")) return
        AppLog.d("PlayerActivity", "AV1 解码器候选=" + av1DecoderCandidates()
                + " 设备下发编码=" + currentVariantCodec)
        val posAtReady = currentPos
        handler.postDelayed({
            if (firstFrameRendered || currentPos != posAtReady) return@postDelayed
            if (player?.isPlaying != true) return@postDelayed
            // 硬解一帧都出不来、但本机有 AV1 软件解码器：先自动切软解再给一次机会
            // （软解慢但至少能出画面），切过仍不行才提示换集。
            if (!decoderSoft && !av1SoftRetried && hasSoftwareAv1Decoder()) {
                av1SoftRetried = true
                AppLog.d("PlayerActivity", "AV1 首帧超时 → 自动切软解重试 vid="
                        + vidList.getOrNull(posAtReady))
                decoderSoft = true
                rebuildPlayer()
                return@postDelayed
            }
            AppLog.e("PlayerActivity", "AV1 集 " + (AV1_FIRST_FRAME_TIMEOUT_MS / 1000)
                    + "s 未渲染首帧（有声黑屏）vid=" + this.vidList.getOrNull(this.currentPos), null)
            player?.pause()
            showError("该集片源是 AV1，本机解码器只出声音不出画面，请按上下键换一集", true,
                    reason = "av1_no_frame")
        }, AV1_FIRST_FRAME_TIMEOUT_MS)
    }

    /**
     * 列出本机所有 AV1 解码器（含软件解码器）。AV1 有声黑屏时用它判断：
     * 是硬解吃不下这份码流，还是压根没有可用的软件解码器可以绕开。
     */
    private fun av1DecoderCandidates(): String {
        val names = ArrayList<String>()
        try {
            val list = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (info.isEncoder) continue
                if (info.supportedTypes.any { it.equals("video/av01", true) }) names.add(info.name)
            }
        } catch (t: Throwable) {
            return "查询失败:" + (t.message ?: "")
        }
        return if (names.isEmpty()) "无" else names.joinToString(", ")
    }

    /** 本机是否存在 AV1 软件解码器（能绕开「configure 成功但解不出帧」的硬解）。 */
    private fun hasSoftwareAv1Decoder(): Boolean {
        val lower = av1DecoderCandidates().toLowerCase()
        if (lower == "无" || lower.startsWith("查询失败")) return false
        // AOSP/Google 软解命名：c2.android.av1.decoder / OMX.google.av1.decoder / .sw.
        return lower.contains("google") || lower.contains("c2.android")
                || lower.contains("software") || lower.contains(".sw.")
    }

    /**
     * 切换解码方式并立刻生效：释放旧播放器、按新方式重建、从当前位置续播。
     * 因为解码器是构建期决定的（RenderersFactory），无法热切换，必须重建播放器。
     */
    private fun cycleDecoder() {
        decoderSoft = !decoderSoft
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_DECODER_SOFT, decoderSoft).apply()
        // 解码方式已换，上一集对「软解/硬解」的判定不再成立。切回硬解时必须立刻清掉，
        // 否则取流上限与缓存标记仍按软解降档走：命中 _720s 缓存、播 720P 而不重新取流
        // （BUG-136）。切到软解时清掉也无碍——decoderSoft 已让降档生效。
        softDecoding = false
        updateDecoderLabel()
        // 解码方式影响「软解降档」文案与实时生效的上限（BUG-137：原来要重开菜单才刷新）
        updateQualityLabel()
        // 切回硬解时倍速不再受限，文案里的「（软解上限 1.5x）」要同步消失（O-06）
        updateSpeedLabel()
        val label = getString(if (decoderSoft) R.string.menu_decoder_soft else R.string.menu_decoder_hard)
        // 手动切回硬解＝用户显式要求再试 HEVC：清掉落盘的持久否决，否则取流会一直
        // 只要 H.264，用户看到的现象就是「切硬解没用」。
        if (!decoderSoft) {
            try {
                if (HevcVeto.clear(this)) toast(getString(R.string.hevc_veto_cleared))
            } catch (e: Throwable) {
                AppLog.d("PlayerActivity", "HevcVeto.clear 失败: " + (e.message ?: ""))
            }
        }
        toast(getString(R.string.menu_decoder_switched, label))
        rebuildPlayer()
    }

    /**
     * 菜单「收藏此剧 / 取消收藏」。
     *
     * 刷短剧是「换着看」的形态，用户对某部剧感兴趣时必须退出播放器再找详情页
     * 才能收藏，路径太长；换剧又是高频动作，没这个入口用户根本留不住刚刷到的剧。
     * 收藏与历史/详情页共用同一份 WatchHistory，换剧后 seriesId 已是新剧，
     * 收藏的自然是当前在播的那部。
     */
    private fun toggleFavoriteFromMenu() {
        if (seriesId.isEmpty()) return
        val fav = try { App.watchHistory.toggleFavorite(seriesId, title, cover) } catch (_: Exception) { false }
        toast(getString(if (fav) R.string.favorite_added else R.string.favorite_removed))
        updateFavoriteLabel()
    }

    /** 菜单「剧集详情」：跳详情页看简介/全部剧集/收藏状态；返回后 onResume 自动续播。 */
    private fun openSeriesDetail() {
        if (seriesId.isEmpty()) return
        recordHistory(force = true)
        val intent = Intent(this, DetailActivity::class.java)
        intent.putExtra(DetailActivity.EXTRA_SERIES_ID, seriesId)
        intent.putExtra(DetailActivity.EXTRA_TITLE, title)
        intent.putExtra(DetailActivity.EXTRA_COVER, cover)
        startActivity(intent)
    }

    /** 菜单收藏项文案：「收藏此剧」/「取消收藏」，随当前剧状态刷新。 */
    private fun updateFavoriteLabel() {
        val fav = try { seriesId.isNotEmpty() && App.watchHistory.isFavorite(seriesId) } catch (_: Exception) { false }
        menuFavorite.text = getString(if (fav) R.string.menu_favorite_remove else R.string.menu_favorite_add)
    }

    /** 用当前解码方式重建播放器，保持本集播放位置与播放状态。 */
    private fun rebuildPlayer() {
        val old = player ?: return
        val resumeMs = try { old.currentPosition } catch (_: Exception) { 0L }
        val wasPlaying = old.isPlaying
        try { old.release() } catch (_: Exception) {}
        player = buildPlayer()
        player!!.setVideoSurfaceView(surfaceView)
        player!!.setVideoFrameMetadataListener(frameHeartbeat)
        player!!.setAudioAttributes(AudioAttributes.DEFAULT, /*handleAudioFocus=*/true)
        try { player!!.setWakeMode(C.WAKE_MODE_NETWORK) } catch (_: Exception) {}
        player!!.addListener(playerListener)
        player!!.addAnalyticsListener(frameAnalytics)
        pendingResumeMs = resumeMs
        resumedThisEpisode = true
        AppLog.d("PlayerActivity", "重建播放器 decoderSoft=$decoderSoft resume=${resumeMs}ms")
        playCurrent()
    }

    /** 更新解码菜单文案为「解码：硬解 / 软解」。 */
    private fun updateDecoderLabel() {
        menuDecoder.text = getString(R.string.menu_decoder) + "：" +
                getString(if (decoderSoft) R.string.menu_decoder_soft else R.string.menu_decoder_hard)
    }

    /** 循环切换倍速档位并持久化。 */
    private fun cycleSpeed() {        speedIndex = (speedIndex + 1) % SPEEDS.size
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt(PREF_SPEED, speedIndex).apply()
        updateSpeedLabel()
        applySpeed()
        updateEpisodeInfo()
        toast(getString(R.string.menu_speed) + "：" + SPEEDS[speedIndex].toString() + "x"
                + if (isSpeedCapped()) {
                    "（本机软解，实际按 " + SOFT_DECODE_MAX_SPEED + "x 播放）"
                } else "")
    }

    /**
     * 实际生效的倍速：软解时封顶 [SOFT_DECODE_MAX_SPEED]。
     *
     * 为什么：音画同步由音频时钟主导，解码喂不上帧时播放器只能丢帧，
     * 表现就是「声音正常、画面越来越慢」。1080p HEVC 软解在低端电视上
     * 1x 都已经每秒丢 20~35 帧（2026-11-02 Konka T963 线上日志），
     * 2x 只会更糟，所以软解时不给到 1.5x 以上。
     */
    private fun effectiveSpeed(): Float {
        val requested = SPEEDS[speedIndex]
        val soft = softDecoding || decoderSoft
        return if (soft && requested > SOFT_DECODE_MAX_SPEED) SOFT_DECODE_MAX_SPEED else requested
    }

    /** 用户选的倍速是否被软解上限压低了。 */
    private fun isSpeedCapped(): Boolean = effectiveSpeed() < SPEEDS[speedIndex]

    /** 诊断日志用的当前状态（实际倍速 + 实际清晰度）。 */
    private fun playbackTag(): String {
        // 竖屏剧的服务端 height 是长边（1920），日志曾被误打成「1912P/1920P」；
        // 与菜单标签统一取实际画面短边（1080P）。
        val side = actualQualityHeight()
        val quality = if (side > 0) side.toString() + "P" else "?"
        return " 倍速=" + effectiveSpeed() + "x 清晰度=" + quality
    }

    /** 将当前倍速应用到播放器与弹幕时钟（软解时自动降到安全值）。 */
    private fun applySpeed() {
        val speed = effectiveSpeed()
        lastAppliedSpeed = speed
        player?.setPlaybackParameters(PlaybackParameters(speed))
        danmakuView.setRate(speed)
    }

    private fun updateSpeedLabel() {
        val cap = if (isSpeedCapped()) "（软解上限 " + SOFT_DECODE_MAX_SPEED + "x）" else ""
        menuSpeed.text = getString(R.string.menu_speed) + "：" + SPEEDS[speedIndex].toString() + "x" + cap
    }

    /** 切换弹幕开关并持久化。 */
    private fun toggleDanmaku() {
        danmakuEnabled = !danmakuEnabled
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_DANMAKU, danmakuEnabled).apply()
        updateDanmakuLabel()
        applyDanmakuVisibility()
        // 重新打开弹幕时，当前窗口可能已被标记为"已拉取"（当时开关是关的，拉取被
        // 跳过），这里清掉标记让它重新拉一次，否则要等下一个 30s 窗口才出弹幕。
        if (danmakuEnabled) {
            resetDanmakuChain(player?.currentPosition ?: 0L, clearView = false)
        }
        toast(if (danmakuEnabled) getString(R.string.menu_danmaku_on) else getString(R.string.menu_danmaku_off))
    }

    private fun updateDanmakuLabel() {
        menuDanmaku.text = if (danmakuEnabled) getString(R.string.menu_danmaku_on) else getString(R.string.menu_danmaku_off)
    }

    /** 弹幕字号循环切换：小 → 中 → 大，立即生效并持久化。 */
    private fun cycleDanmakuSize() {
        danmakuScaleIndex = (danmakuScaleIndex + 1) % DANMAKU_SCALES.size
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putInt(PREF_DANMAKU_SCALE, danmakuScaleIndex).apply()
        applyDanmakuScale()
        updateDanmakuSizeLabel()
        toast(getString(R.string.menu_danmaku_size) + "：" + danmakuScaleLabel())
    }

    private fun applyDanmakuScale() {
        danmakuView.setTextScale(DANMAKU_SCALES[danmakuScaleIndex])
    }

    private fun danmakuScaleLabel(): String = getString(
        when (danmakuScaleIndex) {
            0 -> R.string.danmaku_scale_small
            2 -> R.string.danmaku_scale_large
            else -> R.string.danmaku_scale_medium
        }
    )

    private fun updateDanmakuSizeLabel() {
        menuDanmakuSize.text = getString(R.string.menu_danmaku_size) + "：" + danmakuScaleLabel()
    }

    /** 弹幕区域循环切换：上部 → 中部 → 全屏，立即生效并持久化。 */
    private fun cycleDanmakuArea() {
        danmakuAreaIndex = (danmakuAreaIndex + 1) % DANMAKU_AREAS.size
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putInt(PREF_DANMAKU_AREA, danmakuAreaIndex).apply()
        applyDanmakuArea()
        updateDanmakuAreaLabel()
        toast(getString(R.string.menu_danmaku_area) + "：" + danmakuAreaLabel())
    }

    private fun applyDanmakuArea() {
        danmakuView.setAreaRatio(DANMAKU_AREAS[danmakuAreaIndex])
    }

    private fun danmakuAreaLabel(): String = getString(
        when (danmakuAreaIndex) {
            0 -> R.string.danmaku_area_top
            2 -> R.string.danmaku_area_full
            else -> R.string.danmaku_area_middle
        }
    )

    private fun updateDanmakuAreaLabel() {
        menuDanmakuArea.text = getString(R.string.menu_danmaku_area) + "：" + danmakuAreaLabel()
    }

    private fun applyDanmakuVisibility() {
        danmakuView.visibility = if (danmakuEnabled) View.VISIBLE else View.GONE
    }

    /** 每个 500ms 轮询里更新弹幕时钟；当前已拉取尾部落后于播放前瞻时沿 cursor 链续拉。 */
    private fun updateDanmaku(p: ExoPlayer, pos: Long, dur: Long) {
        if (!danmakuEnabled) return
        danmakuView.setPositionMs(pos)
        danmakuView.setPlaying(p.isPlaying)
        danmakuView.setRate(SPEEDS[speedIndex])
        if (dur <= 0) return
        // 链尾落后于当前位置（如慢网欠账），重置游标从当前位置重新接续，避免卡在死链
        if (danmakuChainNextMs > 0 && pos - danmakuChainNextMs > DANMAKU_CHAIN_STALE_MS) {
            resetDanmakuChain(pos, clearView = false)
        }
        if (danmakuEndReached || danmakuChainInFlight) return
        if (danmakuChainAttempts >= DANMAKU_MAX_ATTEMPTS) return
        if (System.currentTimeMillis() < danmakuNextRetryAt) return
        // 前瞻覆盖到 pos + 90s 即暂停，播到接近尾部再续拉，整集弹幕一次接齐
        if (danmakuChainNextMs < pos + DANMAKU_LOOKAHEAD_MS) {
            fetchDanmakuChain(pos, dur)
        }
    }

    /** 重置弹幕游标链；clearView=true 用于切集（清空画面弹幕），false 保留已在屏弹幕避免闪断。 */
    private fun resetDanmakuChain(fromPos: Long, clearView: Boolean) {
        danmakuJob?.cancel()
        danmakuJob = null
        danmakuChainInFlight = false
        danmakuCursor = NetClient.danmakuSeedCursor(fromPos)
        danmakuChainNextMs = fromPos
        danmakuEndReached = false
        danmakuChainAttempts = 0
        danmakuNextRetryAt = 0L
        if (clearView) danmakuView.reset()
    }

    /**
     * 预加载当前集之后的若干集：提前请求 videoModel 并下载解密到本地缓存文件。
     * 切集（含选集弹窗跳转）时若缓存命中则跳过网络直接起播，实现丝滑切集。
     *
     * 设计要点：
     *  - **串行**下载（一次一集）：并发会抢带宽拖慢当前集，且 remux 瞬时内存
     *    占用叠加，低内存盒子（823MB）容易 OOM。
     *  - **以文件存在为准**判断是否需要预取，自校正、无内存状态漂移。
     *  - 由 500ms 进度回调反复调用，切集后新窗口会自动补上；prefetchRunning
     *    保证同一时刻只有一个预取循环在跑。
     *  - 失败后按 [PREFETCH_FAIL_BACKOFF_MS] 退避（按当前倍速折算壁钟），
     *    不再永久拉黑该集：一次网络瞬断不该让整部剧后续集数全部失去缓存。
     */
    /**
     * 刷短剧模式：预下载「下一部」的第 1 集。
     *
     * 为什么单独一条：feed 模式下每播完一部就换下一部，[prefetchNext] 预取的是
     * 「同一部的下一集」，对换剧毫无帮助——线上日志里每次换剧都是现场下载+解密
     * （8~17MB，1~4 秒），用户体感就是「加载慢」。
     */
    /**
     * 首播降档后的后台升级：备好当前集的高档，再按进度切过去。
     *
     * 加密片源必须整集下载+解密重封装才能播（一集 28~40MB，3~4MB/s 下 8~13 秒）。
     * 先用 720P（体积约 1/3）把画面顶上，用户 3~5 秒内就能看；同时后台下 1080P，
     * 备好后按当前进度切回（切换只读本地文件，约 0.3~1 秒）。
     */
    /** 当前是否 WiFi（预下载/高清升级只在 WiFi 做，移动网络省流量也更稳）。 */
    private fun isOnWifi(): Boolean {
        // ⚠️ 必须用 API 21 可用的 API：activeNetwork / getNetworkCapabilities 是 API 23+，
        // 在 Android 5.1 电视（HaierT962，API 22）上会抛 NoSuchMethodError——那是 Error
        // 不是 Exception，原来的 catch(Exception) 接不住，直接闪退回主页（线上 2.3.0 事故）。
        // 另外判定失败时按「是 WiFi」处理：宁可多做预取，也别因为探测不到就砍掉功能。
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE)
                    as? android.net.ConnectivityManager ?: return true
            @Suppress("DEPRECATION")
            val info = cm.activeNetworkInfo ?: return true
            @Suppress("DEPRECATION")
            info.isConnected && info.type == android.net.ConnectivityManager.TYPE_WIFI
        } catch (t: Throwable) {
            true
        }
    }

    /** 低端盒子（<2GB 内存）不做高清升级：多下一次 1080P 只会更卡。 */
    private fun boostViable(): Boolean =
        DeviceInfo.totalMemoryMb() >= BOOST_MIN_MEMORY_MB

    private fun maybeStartStartupBoost() {
        if (startupCapHeight <= 0 || startupCapped) return
        // 电视/移动网络保护：低内存盒子或非 WiFi 时不做升级，直接停在 720P
        if (!boostViable() || !isOnWifi()) {
            startupCapped = true
            AppLog.d("PlayerActivity", "跳过首播升级（内存=" + DeviceInfo.totalMemoryMb()
                    + "MB wifi=" + isOnWifi() + "）")
            return
        }
        startupCapped = true
        val vid = vidList.getOrNull(currentPos) ?: return
        val target = normalMaxHeight()
        // 已经播在高档（首播降档未生效 / 服务端回落高档）时不要再下一份同档：
        // 日志实证 219/235 都是「选中=1080P」却仍打「首播升级 720P→0P 就绪」，
        // 白下 12~15MB，还和紧跟着的下一集预取抢 CDN 带宽。
        if (target > 0 && currentVariantHeight >= target) {
            startupCapHeight = 0
            AppLog.d("PlayerActivity", "跳过首播升级：已播 " + currentVariantHeight
                    + "P ≥ 目标 " + target + "P vid=" + vid)
            return
        }
        scope.launch {
            try {
                val video = withContext(Dispatchers.IO) {
                    App.netClient.videoModel(vid, target, qualityIndex != QUALITY_AUTO, detailSeriesId())
                }
                // ⚠️ 不能走 prepareClearFile：它按 vid+档位缓存，720P 起播时已经把
                // clear_<vid>_auto720.mp4 写好了，这里会直接命中缓存返回 720P 文件，
                // 等于「永远升不上去」（线上就是这个表现）。
                // 升级专用文件名，确保真的下载一次高清版。
                val hiFile = withContext(Dispatchers.IO) { downloadVariantTo(video, "_hi") }
                if (hiFile == null || !hiFile.exists() || hiFile.length() <= 0L) return@launch
                if (vidList.getOrNull(currentPos) != vid) return@launch
                if (isFinishing || isDestroyed) return@launch
                val pos = player?.currentPosition ?: 0L
                AppLog.d("PlayerActivity", "首播升级 720P→" + target + "P 就绪，切回高清 vid=" + vid
                        + " 位置=" + pos)
                startupCapHeight = 0
                startPlayback(Uri.fromFile(hiFile))
                // 切到高清后立刻清掉低档那份，避免同一集在磁盘上占两份
                val lowFile = File(cacheDir, "clear_" + vid + "_" + cacheTag() + ".mp4")
                if (lowFile.exists() && lowFile.absolutePath != hiFile.absolutePath) {
                    lowFile.delete()
                }
            } catch (e: Exception) {
                AppLog.d("PlayerActivity", "首播升级失败（保持低档）：" + (e.message ?: ""))
            }
        }
    }

    /** 把指定 video 模型的首个可用变体下载+解密到「升级专用」文件名；失败返回 null。 */
    private fun downloadVariantTo(video: NetClient.VideoModel, suffix: String): File? {
        val out = File(cacheDir, "clear_" + video.videoId + "_" + cacheTag() + suffix + ".mp4")
        if (out.exists() && out.length() > 0L) return out
        for (v in video.variants) {
            if (v.encrypted && v.cencKey == null) continue
            try {
                downloadAndPrepare(
                    v.urls,
                    if (v.encrypted) v.cencKey else null,
                    video.videoId, out, 0L, prefetch = false)
                if (out.exists() && out.length() > 0L) return out
            } catch (e: Exception) {
                AppLog.d("PlayerActivity", "升级下载变体失败 codec=" + v.codec + " " + (e.message ?: ""))
            }
        }
        return null
    }

    private fun prefetchFeedNext() {
        val ids = feedIds ?: return
        if (prefetchRunning || streamingCurrent) return
        // 移动网络不预下载（一集 28~40MB，费流量也抢带宽）
        if (!isOnWifi()) return
        val idx = feedIndex + 1
        if (idx < 0 || idx >= ids.size) return
        if (freeHeapBytes() < PREFETCH_MIN_FREE_HEAP_BYTES) return
        prefetchRunning = true
        prefetchJob = scope.launch {
            try {
                val detail = withContext(Dispatchers.IO) { App.netClient.detail(ids[idx]) }
                val first = detail.episodes.minByOrNull { it.index } ?: return@launch
                if (findCachedClearFile(first.vid) != null) {
                    AppLog.d("PlayerActivity", "feed 下一部首集已在缓存 " + detail.title)
                    return@launch
                }
                // 预取窗口内也不做同剧下一集：feed 模式下一步必然是换剧
                val video = withContext(Dispatchers.IO) {
                    App.netClient.videoModel(first.vid, maxVariantHeight(), qualityIndex != QUALITY_AUTO, detailSeriesId())
                }
                withContext(Dispatchers.IO) {
                    for (v in video.variants) {
                        if (v.encrypted && v.cencKey == null) continue
                        try {
                            downloadAndPrepare(
                                v.urls,
                                if (v.encrypted) v.cencKey else null,
                                video.videoId, clearFile(video.videoId), 0L, prefetch = true)
                            break
                        } catch (_: Exception) {
                        }
                    }
                }
                AppLog.d("PlayerActivity", "feed 预下载下一部首集完成 " + detail.title)
            } catch (e: Exception) {
                AppLog.d("PlayerActivity", "feed 预下载失败 " + (e.message ?: ""))
            } finally {
                prefetchRunning = false
            }
        }
    }

    private fun prefetchNext() {
        if (prefetchRunning) return
        // 当前集在边下边播：预加载下一集会抢同一根带宽，把正在播的流拖到缓冲。
        // 流播起播本身只要一两秒，预加载收益不值得这个代价。
        if (streamingCurrent) return
        // 软解时不再一刀切跳过预取：软解本来就是 CPU 吃紧，若连下一集也要现场
        // 取流+下载+解密（线上实测 2~3.5s/集），连播体感就是「比旧版卡」。
        // 真正要防的是堆爆（1.3GB 老盒子软解高分辨率会 OOM），交给下面的
        // 堆余量判定兜住；余量不足时仍跳过。
        // 堆余量不足也不预取：重封装瞬时峰值要吃几十 MB，先保住正在播的这一集。
        if (freeHeapBytes() < PREFETCH_MIN_FREE_HEAP_BYTES) {
            AppLog.d("PlayerActivity", "堆余量不足，跳过预加载 free="
                    + freeHeapBytes() / 1024 / 1024 + "MB")
            return
        }
        // 媒体 CDN 限流冷却中：不发起任何预加载，等窗口过去
        if (System.currentTimeMillis() < mediaCooldownUntil) return
        if (mediaCooldownActive) {
            // 冷却结束：清失败退避，让窗口内的集重新预取
            mediaCooldownActive = false
            prefetchRetryAt.clear()
        }
        // 找出预取窗口内尚未缓存的集（currentPos+1 .. currentPos+PREFETCH_AHEAD）
        val pending = ArrayList<Int>()
        val end = minOf(currentPos + PREFETCH_AHEAD, vidList.size - 1)
        val now = System.currentTimeMillis()
        for (p in (currentPos + 1)..end) {
            val vid = vidList.getOrNull(p) ?: continue
            val retryAt = prefetchRetryAt[vid] ?: 0L
            if (now < retryAt) continue
            if (findCachedClearFile(vid) != null) continue
            pending.add(p)
        }
        if (pending.isEmpty()) return

        prefetchRunning = true
        val gen = playGen
        prefetchJob = scope.launch {
            // 收尾时把 prefetchJob 置回 null（仅当仍是自己）：waitForPrefetchFile
            // 据此区分「本集预取已出结果」与「新一轮预取接管了字段」
            val self = coroutineContext[Job]
            try {
                for (pos in pending) {
                    if (gen != playGen) {
                        // 已切集：本窗口的目标已过期。补日志——旧实现静默 return，
                        // 线上 2.0.6 日志里预取相关只有 3 条，无法判断预取是否在跑。
                        AppLog.d("PlayerActivity", "预加载窗口作废 pos=$pos gen=$gen/$playGen")
                        return@launch
                    }
                    val vid = vidList.getOrNull(pos) ?: continue
                    if (findCachedClearFile(vid) != null) continue
                    var ok = false
                    var rateLimited = false
                    var cancelled = false
                    // 供 playCurrent 判断「马上要播的这一集是否正在预取」，命中则不取消
                    prefetchTargetVid = vid
                    try {
                        AppLog.d("PlayerActivity", "预加载 pos=$pos vid=$vid")
                        val video = withContext(Dispatchers.IO) {
                            App.netClient.videoModel(vid, maxVariantHeight(),
                                    qualityIndex != QUALITY_AUTO, detailSeriesId())
                        }
                        withContext(Dispatchers.IO) {
                            // ⚠️ 与 prepareClearFile 保持一致：明文变体（encrypted=false）
                            // 必须直下，旧代码 `if (!v.encrypted) continue` 会让全明文片源
                            // 一集都预加载不成功，切到该集时只能现场下载（转圈很久）。
                            if (video.variants.isNotEmpty()) {
                                for (v in video.variants) {
                                    if (v.encrypted && v.cencKey == null) continue
                                    try {
                                        downloadAndPrepare(
                                            v.urls,
                                            if (v.encrypted) v.cencKey else null,
                                            video.videoId, clearFile(video.videoId), 0L,
                                            prefetch = true)
                                        ok = true
                                        break
                                    } catch (e: Exception) {
                                        AppLog.e("PlayerActivity", "预加载变体失败", e)
                                        // 429 说明整个媒体 CDN 在限流：换变体（同一批
                                        // 域名）只会继续撞墙，每个变体还要白等一轮退避
                                        //（约 14s）。直接跳出，交给下面统一切换冷却。
                                        if (e.message?.contains("HTTP 429") == true) {
                                            rateLimited = true
                                            break
                                        }
                                    }
                                }
                            }
                            // 兜底仅在「确实拿到 urls」时走，空数组会让下载器内部
                            // urls[0] 越界（MiTV-MFTR0 日志：Index 0 out of bounds for length 0）
                            if (!ok && !rateLimited && video.urls.isNotEmpty()) {
                                try {
                                    downloadAndPrepare(
                                        video.urls,
                                        if (video.encrypted) video.cencKey else null,
                                        video.videoId, clearFile(video.videoId), 0L,
                                        prefetch = true)
                                    ok = true
                                } catch (e: Exception) {
                                    AppLog.e("PlayerActivity", "预加载兜底失败", e)
                                    if (e.message?.contains("HTTP 429") == true) rateLimited = true
                                }
                            }
                        }
                    } catch (e: Throwable) {
                        // 失败不打扰用户：切集时走正常路径（playCurrent 会重新取流）。
                        // 退避而非永久拉黑——旧实现（failedPrefetch 永久 Set）一次瞬断
                        //（stream was reset: CANCEL）就把这集永久排除，之后每 500ms
                        // 轮询都静默跳过，看起来像「预加载从没跑过」。
                        cancelled = e.message?.contains("cancel", ignoreCase = true) == true
                        if (!cancelled) markPrefetchFailed(vid)
                        if (e.message?.contains("HTTP 429") == true) rateLimited = true
                        AppLog.d("PlayerActivity", "预加载失败 pos=$pos: " + (e.message ?: ""))
                    } finally {
                        prefetchTargetVid = null
                    }
                    // 限流熔断必须在 gen 检查之前：切集瞬间撞 429 时（线上最高频
                    // 时序，MiTV 1.1.3 19:21:59.846），冷却若被 gen 提前 return
                    // 跳过，熔断失效，预加载继续逐集撞限流（QA BUG-001）。
                    if (rateLimited) {
                        // 媒体 CDN 限流：熔断本轮预加载，冷却后再继续。
                        // 旧实现失败也立刻推进下一集，连环请求把限流窗口一直续着。
                        mediaCooldownUntil = System.currentTimeMillis() + PREFETCH_COOLDOWN_MS
                        mediaCooldownActive = true
                        AppLog.d("PlayerActivity", "预加载限流，冷却 ${PREFETCH_COOLDOWN_MS / 1000}s")
                        return@launch
                    }
                    if (gen != playGen) return@launch
                    if (ok) {
                        AppLog.d("PlayerActivity", "预加载完成 pos=$pos vid=$vid")
                    } else if (!cancelled) {
                        markPrefetchFailed(vid)
                    } else {
                        AppLog.d("PlayerActivity", "预加载被取消 pos=$pos vid=$vid")
                    }
                }
            } finally {
                prefetchRunning = false
                prefetchTargetVid = null
                if (prefetchJob === self) prefetchJob = null
            }
        }
    }

    /**
     * 等待「本集那个」在途预取（[adoptedJob]）把本集写成明文缓存
     * （IO 线程轮询，上限 [PREFETCH_ADOPT_WAIT_MS]）。
     *
     * 终判只认 adoptedJob 自己：prefetchJob 字段一旦不再指向它
     * （预取收尾时置 null，或被新一轮预取替换成别的任务），本集的预取就
     * 再也不会产出文件，立即返回最终检查结果——不空转，也不误伤新任务。
     */
    private suspend fun waitForPrefetchFile(vid: String, adoptedJob: Job?): File? =
        withContext(Dispatchers.IO) {
            if (adoptedJob == null) return@withContext findCachedClearFile(vid)
            val deadline = System.currentTimeMillis() + PREFETCH_ADOPT_WAIT_MS
            while (System.currentTimeMillis() < deadline) {
                findCachedClearFile(vid)?.let { return@withContext it }
                if (prefetchJob !== adoptedJob) return@withContext findCachedClearFile(vid)
                delay(150L)
            }
            null
        }

    /**
     * 预取失败退避：同一集在退避期内不再重试，避免每 500ms 轮询形成请求风暴。
     * 退避基线按当前播放倍速折算——2.0x 时每集壁钟只有一半，固定 60s 会
     * 连错过好几集的预取窗口（用户选「倍速看剧」时预加载几乎失效）。
     */
    private fun markPrefetchFailed(vid: String) {
        val speed = SPEEDS[speedIndex].coerceAtLeast(0.5f)
        val backoff = (PREFETCH_FAIL_BACKOFF_MS / speed).toLong().coerceAtLeast(10_000L)
        prefetchRetryAt[vid] = System.currentTimeMillis() + backoff
        AppLog.d("PlayerActivity", "预加载退避 " + backoff + "ms vid=" + vid)
    }

    /**
     * 沿服务端 cursor 链连续翻页拉弹幕。
     * 服务端分页只认 cursor：cursor="" 会忽略 start_offset_time 恒回第一页（约前 64s），
     * 旧实现每个 30s 窗口都传 cursor=""，导致 64s 后所有窗口过滤区间为空、整集后半段弹幕为 0。
     */
    private fun fetchDanmakuChain(fromPos: Long, dur: Long) {
        val vid = vidList.getOrNull(currentPos) ?: return
        val gen = playGen
        danmakuChainInFlight = true
        val startCursor = if (danmakuChainNextMs <= 0L) NetClient.danmakuSeedCursor(fromPos) else danmakuCursor
        danmakuCursor = startCursor
        var chainNext = if (danmakuChainNextMs <= 0L) fromPos else danmakuChainNextMs
        danmakuJob = scope.launch {
            var added = 0
            var pages = 0
            try {
                while (pages < DANMAKU_MAX_PAGES_PER_ROUND) {
                    val cur = danmakuCursor
                    val page = withContext(Dispatchers.IO) {
                        App.netClient.danmakuPage(seriesId, vid, chainNext, dur, cur, false)
                    }
                    if (gen != playGen) return@launch
                    if (!danmakuEnabled) break
                    danmakuView.addItems(page.items)
                    added += page.items.size
                    pages++
                    val nextCur = page.nextCursor
                    if (!page.hasMore || nextCur.isEmpty() || nextCur == cur) {
                        danmakuEndReached = true
                        break
                    }
                    danmakuCursor = nextCur
                    chainNext = if (page.endOffsetMs > chainNext) page.endOffsetMs + 1 else chainNext + DANMAKU_PAGE_FALLBACK_MS
                    danmakuChainNextMs = chainNext
                    if (dur > 0 && chainNext >= dur) {
                        danmakuEndReached = true
                        break
                    }
                    // 已覆盖播放前瞻且至少拉过一轮后停下，剩余部分随播放推进续拉
                    if (chainNext >= fromPos + DANMAKU_LOOKAHEAD_MS) break
                }
                danmakuChainAttempts = 0
                danmakuNextRetryAt = 0L
                AppLog.d("PlayerActivity", "弹幕链拉取 pages=$pages 新增 $added 条 覆盖至 " + danmakuChainNextMs
                        + "ms end=" + danmakuEndReached)
            } catch (e: Throwable) {
                // 必须接 Throwable（含 LinkageError），弹幕失败绝不影响观看
                if (gen != playGen) return@launch
                val attempts = danmakuChainAttempts + 1
                danmakuChainAttempts = attempts
                if (attempts < DANMAKU_MAX_ATTEMPTS) {
                    danmakuNextRetryAt = System.currentTimeMillis() + DANMAKU_RETRY_DELAY_MS
                }
                AppLog.d("PlayerActivity", "弹幕链拉取失败(第" + attempts + "次): "
                        + (e.message ?: e.javaClass.simpleName))
            } finally {
                if (gen == playGen) danmakuChainInFlight = false
            }
        }
    }

    /** 按当前模式 + 视频真实比例设置画面缩放。 */
    private fun applyAspectRatio() {
        // 显示比例：竖屏视频（h > w）在横屏 TV 上保持竖条比例，人不会被拉胖
        val displayW = videoWidth.toFloat()
        val displayH = videoHeight.toFloat()
        when (ASPECT_MODES[aspectMode]) {
            AspectMode.FIT -> {
                videoContainer.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                if (displayW > 0 && displayH > 0) {
                    videoContainer.setAspectRatio(displayW / displayH)
                }
            }
            AspectMode.STRETCH -> {
                videoContainer.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
            }
            AspectMode.ORIGINAL -> {
                videoContainer.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH
            }
            AspectMode.FILL -> {
                videoContainer.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                if (displayW > 0 && displayH > 0) {
                    videoContainer.setAspectRatio(displayW / displayH)
                }
            }
        }
    }

    /* ==================== 切集 ==================== */

    private fun switchEpisode(pos: Int) {
        if (switchingEpisode) {
            // 切集准备中（下载+解密可能数秒）：给个反馈，否则用户以为遥控失灵
            toast("正在切换…")
            return
        }
        if (pos < 0) {
            toast(getString(R.string.first_episode))
            return
        }
        if (pos >= vidList.size) {
            toast(getString(R.string.last_episode))
            return
        }
        switchingEpisode = true
        switchStartedAt = System.currentTimeMillis()
        // 先落盘当前集进度，再切走（此刻 currentPos 仍指向旧集，读到的位置有效）
        recordHistory(force = true)
        // 只暂停不 stop：SurfaceView 保留上一集最后一帧（不黑屏），音频立即停。
        // 旧实现在这里 releasePlayer()（stop + clearMediaItems）会把解码器拆掉，
        // 每切一集都先黑屏、再重新初始化解码器，是「切集有感」的最大来源。
        // 新集起播由 startPlayback 直接换 MediaItem（缓存命中时几乎是秒换）。
        player?.pause()
        currentPos = pos
        resumePosition = 0
        // 切集后新的一集是全新上下文：重置本集的失败自愈标记（每个 vid 各自计一次）
        autoDecodeRetryVid = null
        autoHevcSkipVid = null
        autoSoftFailoverVid = null
        ioRetriedVid = null
        // 低内存替代降档只对「本次播放」有效，切集即清（见 tryLowMemoryAlternatives）
        lowMemAltCapHeight = 0
        // 清理「新预取窗口之外」的明文临时文件。
        // 关键：不能整目录删——新窗口（当前集起 PREFETCH_AHEAD 集）里若已有
        // 预加载文件，删掉会让缓存永远命中不了（预加载失效、切集又变卡）。
        val keep = HashSet<String>()
        val keepEnd = minOf(pos + PREFETCH_AHEAD, vidList.size - 1)
        for (k in pos..keepEnd) vidList.getOrNull(k)?.let { keep.add(it) }
        cleanupClearFiles(keep = keep)
        playCurrent()
        // 切集不弹边栏（用户诉求：只有暂停/拖进度条才显示）；集号变化由
        // 顶栏 episode_info 承载，会在下次暂停/拖动时看到。
        // 注意：switchingEpisode 不在这里复位——要等新集真正 startPlayback
        // 才解除抑制，否则新集准备期间的 STATE_ENDED 会被误判成"本集播完"再次切集。
    }

    /* ==================== 刷短剧（feed） ==================== */

    /** 是否处于刷短剧模式（首页 dock「刷短剧」进入）。 */
    private fun feedMode(): Boolean = feedIds != null

    /**
     * 拉第 [idx] 部剧的集列表并从第 [startEpPos] 集开播（0-based；传负数表示最后一集）。
     *
     * feed 的换剧不走 [switchEpisode]（那是同剧内按 vidList 下标切），而是整组
     * 替换 seriesId/title/vidList/epList 后重走 [playCurrent]——续播历史、预加载
     * 缓存、弹幕上下文全部按新剧算，与从详情页进入完全一致。
     *
     * 拉 detail 失败/空剧时自动顺延下一部（最多把存量试一遍），保证「刷」不断档。
     */
    private fun loadFeedSeries(idx: Int, startEpPos: Int = 0) {
        val ids = feedIds ?: return
        if (idx < 0 || idx >= ids.size) return
        if (feedOpening) return
        feedOpening = true
        // 复用切集准备期的状态：抑制杂散 STATE_ENDED、隐藏/恢复转圈、超时兜底
        switchingEpisode = true
        switchStartedAt = System.currentTimeMillis()
        handler.removeCallbacks(switchGuardRunnable)
        handler.postDelayed(switchGuardRunnable, SWITCH_GUARD_MS)
        player?.pause()
        scheduleLoading()
        scope.launch {
            try {
                val detail = withContext(Dispatchers.IO) {
                    App.netClient.detail(ids[idx])
                }
                if (idx != feedIndex) return@launch
                // 口味记忆：用户真的刷到了这一部，把它的标签记进本地偏好
                feedTags?.getOrNull(idx)?.let { com.houg.tv.data.FeedTaste.bump(this@PlayerActivity, it) }
                if (detail.episodes.isEmpty()) {
                    // 空剧（推荐流里的下架/异常剧）：静默跳下一部，不打断「刷」的节奏
                    AppLog.d("PlayerActivity", "feed 空剧跳过 id=" + ids[idx])
                    feedOpening = false
                    feedSkipBroken()
                    return@launch
                }
                seriesId = detail.seriesId
                title = feedTitles?.getOrNull(idx) ?: detail.title
                cover = feedCovers?.getOrNull(idx) ?: detail.cover
                val sorted = detail.episodes.sortedBy { it.index }
                vidList = sorted.map { it.vid }
                epList = sorted.map { it.index }
                // 起播集：这部剧上次看到一半（该集有真实进度）就续那一集——
                // 刷剧时来回上下换剧不会把观看位置弄丢；整集看完后进度会被清空
                // （见 markEpisodeCompleted），此时视为没看过，从第 1 集重新刷。
                val lastEp = try { App.watchHistory.lastEpisode(detail.seriesId) } catch (_: Exception) { 0 }
                val resumePos = if (lastEp > 0) epList.indexOf(lastEp) else -1
                val resumeHalf = resumePos >= 0 && try {
                    App.watchHistory.positionOf(detail.seriesId, lastEp) > 0
                } catch (_: Exception) { false }
                currentPos = if (resumeHalf) resumePos
                             else if (startEpPos < 0) vidList.size - 1
                             else startEpPos.coerceIn(0, vidList.size - 1)
                loadedPos = -1
                feedEmptyStreak = 0
                feedOpening = false
                AppLog.d("PlayerActivity", "刷短剧 第" + (idx + 1) + "/" + ids.size
                        + " 部 series=" + detail.seriesId + " 集数=" + vidList.size
                        + " 起播=" + currentPos)
                playCurrent()
            } catch (e: Throwable) {
                if (e is java.util.concurrent.CancellationException) return@launch
                AppLog.e("PlayerActivity", "feed 拉取剧集失败 idx=$idx", e)
                feedOpening = false
                feedSkipBroken()
            }
        }
    }

    /** 一部拉不下来：顺延下一部；存量全试遍仍不行就停住提示（避免递归打转）。 */
    private fun feedSkipBroken() {
        feedEmptyStreak++
        val total = feedIds?.size ?: 0
        if (total == 0 || feedEmptyStreak >= total) {
            feedEmptyStreak = 0
            hideLoading()
            switchingEpisode = false
            releaseSwitchGuard()
            toast(getString(R.string.feed_empty))
            showControls()
            return
        }
        loadFeedSeries(nextFeedIndex(1))
    }

    /** feed 内取下一/上一部的下标；正向下标越界时补一页，再没有就回卷到第 0 部。 */
    private fun nextFeedIndex(step: Int): Int {
        val ids = feedIds ?: return 0
        var next = feedIndex + step
        if (step > 0 && next >= ids.size) {
            if (feedHasMore) prefetchFeedPage()
            next = 0
        }
        if (next < 0) next = ids.size - 1
        feedIndex = next
        return next
    }

    /** 异步追加一页推荐流到 feed 列表（独立于 feedOpening，最多一次在途，失败静默）。 */
    private fun prefetchFeedPage() {
        if (feedPaging || !feedHasMore) return
        feedPaging = true
        scope.launch {
            try {
                val page = withContext(Dispatchers.IO) {
                    App.netClient.recommend(feedOffset, feedSession,
                            SettingsActivity.feedGenreKey(this@PlayerActivity))
                }
                feedHasMore = page.hasMore
                feedOffset = page.nextOffset
                feedSession = page.sessionId
                val known = feedIds ?: emptyList()
                val all = page.dramas.filter { it.id.isNotEmpty() && it.id !in known }
                // 少推看过的：历史里有记录的优先剔掉；剔完太少就保留原样，避免 feed 断流
                val watched = runCatching {
                    App.watchHistory.list().map { it.seriesId }.toSet()
                }.getOrDefault(emptySet())
                val fresh = all.filter { it.id !in watched }
                val rows = if (fresh.size >= 3) fresh else all
                if (rows.isNotEmpty()) {
                    feedIds = known + rows.map { it.id }
                    feedTitles = (feedTitles ?: emptyList()) + rows.map { it.title }
                    feedCovers = (feedCovers ?: emptyList()) + rows.map { it.cover }
                    AppLog.d("PlayerActivity", "feed 追加 " + rows.size
                            + " 部，总数=" + (feedIds?.size ?: 0))
                }
            } catch (e: Throwable) {
                AppLog.d("PlayerActivity", "feed 翻页失败（忽略）: " + (e.message ?: ""))
            } finally {
                feedPaging = false
            }
        }
    }

    /**
     * 手动换剧（遥控器上下键 / 手机上下滑）。
     *
     * @param dir -1 上一部，+1 下一部；起播集统一按观看历史决定（见 [loadFeedSeries]：
     *            看过半集就续那一集，没看过从第 1 集开始）。
     */
    private fun feedSwitch(dir: Int) {
        if (feedOpening) return
        recordHistory(force = true)
        toast(getString(if (dir > 0) R.string.feed_switch_next else R.string.feed_switch_prev))
        loadFeedSeries(nextFeedIndex(dir), 0)
    }

    /**
     * 本部剧播完（自动连播）→ 接下一部第 1 集。
     * 普通模式播完是「停住/提示」，feed 的核心就是永远有下一步。
     */
    private fun feedAutoAdvance() {
        toast(getString(R.string.feed_switch_next))
        loadFeedSeries(nextFeedIndex(1))
    }

    /**
     * 画面上下滑动切集：上滑 = 下一集，下滑 = 上一集。
     *
     * 只「观察」不抢事件：DOWN/MOVE 照常下发给子视图（单击暂停、拖进度条都靠它），
     * 只有纵向位移超阈值且明显压过横向时，才在 UP 这一下由本层吞掉并切集——
     * 吞 UP 是为了不让 SurfaceView 再补发一次点击（否则滑一下会顺手把播放暂停）。
     * 菜单/选集弹窗展开、或正在拖进度条时不参与（手势各有归属）。
     * TV 端不启用（遥控器上下键本来就是切集）。
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (UiScale.isTv(this)) return super.dispatchTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeDownX = ev.x
                swipeDownY = ev.y
                swipeCandidate = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!swipeCandidate) {
                    val dy = abs(ev.y - swipeDownY)
                    val dx = abs(ev.x - swipeDownX)
                    swipeCandidate = dy > dp(SWIPE_SLOP_DP) && dy > dx * 1.5f
                }
            }
            MotionEvent.ACTION_CANCEL -> swipeCandidate = false
            MotionEvent.ACTION_UP -> {
                val swiped = swipeCandidate
                swipeCandidate = false
                if (swiped && !tracking &&
                    menuPanel.visibility != View.VISIBLE &&
                    epPickerRoot.visibility != View.VISIBLE &&
                    abs(ev.y - swipeDownY) >= dp(SWIPE_TRIGGER_DP)
                ) {
                    // 上滑（dy<0）→ 下一部/下一集；下滑 → 上一部/上一集（feed 换剧）
                    if (feedMode()) {
                        feedSwitch(if (ev.y < swipeDownY) 1 else -1)
                    } else {
                        switchEpisode(if (ev.y < swipeDownY) currentPos + 1 else currentPos - 1)
                    }
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /**
     * 一集播完。
     *
     * ⚠️ 用户反馈的「点进去观看短剧会闪退回选集界面」根因就在这里：旧实现无条件
     * 认为 STATE_ENDED 就是"本集看完"，末集直接 finish() → 回到选集页。但切集、
     * seek、解码器初始化失败等场景也会瞬时抛出 STATE_ENDED，于是用户刚进播放页
     * 就被弹回选集页，看起来像"闪退"。
     *
     * 修复：① 切集过程中忽略；② 只在确实播到接近片尾时才认为播完；
     *      ③ 末集不再 finish()，而是停在最后一帧并提示，由用户自己退出。
     */
    private fun onEpisodeComplete() {
        if (switchingEpisode) {
            AppLog.d("PlayerActivity", "忽略切集期间的 STATE_ENDED")
            return
        }
        val p = player
        val dur = p?.duration ?: 0L
        val pos = p?.currentPosition ?: 0L
        // 本集已失败（解码/网络）：不能再当"播完"去切下一集，否则会连环失败跳集
        if (currentEpisodeFailed) {
            AppLog.d("PlayerActivity", "本集起播失败，忽略 STATE_ENDED")
            return
        }
        // ⚠️ duration 未知时 ExoPlayer 返回 C.TIME_UNSET（一个很大的负数）或 0。
        // 此时绝不能当成"播完"——解码器初始化失败/无可用轨道也会抛 STATE_ENDED，
        // 误判会导致进播放页立刻自动跳下一集（观感即"闪退到选集"）。一律忽略。
        if (dur <= 0 || pos < dur - END_TOLERANCE_MS) {
            AppLog.d("PlayerActivity", "忽略虚假 STATE_ENDED pos=$pos dur=$dur")
            return
        }
        // 本集确实播完：清掉本集进度（而非存片尾位置）。
        // 若把片尾位置留作续播点，用户下次进这集会被 seek 到片尾 → 立刻又
        // STATE_ENDED → 又自动跳下一集，而下一集的片尾位置同样被留下，形成
        // 「周而复始自动跳集」（用户反馈的恶性 bug）。markEpisodeCompleted 会
        // 清空该集进度并把 lastEp 推进到本集。
        markEpisodeCompleted()
        if (currentPos + 1 < vidList.size) {
            if (autoNext) {
                switchEpisode(currentPos + 1)
            } else {
                // 设置页关掉了自动连播：停在本集最后一帧，由用户自己选集
                toast(getString(R.string.ep_finished_auto_off, currentEpisode().toString()))
                showControls()
            }
        } else if (feedMode() && autoNext) {
            // 刷短剧：一部播完自动接下一部第 1 集（「刷」的核心是永远有下一步）
            feedAutoAdvance()
        } else {
            // 末集播完：不再自动退出（那是"闪退回选集"的观感），停在原地给提示
            toast(getString(R.string.ep_played_out))
            showControls()
        }
    }

    /** 标记当前集已看完：清空该集进度，避免下次进入又被 seek 到片尾连跳。 */
    private fun markEpisodeCompleted() {
        if (seriesId.isEmpty()) return
        try {
            App.watchHistory.markEpisodeCompleted(seriesId, title, cover, currentEpisode())
        } catch (e: Exception) {
            AppLog.e("PlayerActivity", "标记看完失败", e)
        }
    }

    /** 当前集号：优先取 epList[位置]，列表缺失时退化为「位置 + 1」 */
    private fun currentEpisode(): Int = epList.getOrNull(currentPos) ?: (currentPos + 1)

    /**
     * 写入观看历史（含集内进度）。
     * @param force true 表示关键节点（切集/暂停/退出）必须落盘；false 走节流（10s 一次）
     *
     * WatchHistory 现按「集号→进度」映射存储，写本集不会影响其他集的进度。
     * 仍保留防抹除：位置读不到（prepare 未完成，duration=0 时 currentPosition
     * 恒为 0）时跳过该集的进度写入，只更新时间戳语义由 record() 内部保证。
     */
    private fun recordHistory(force: Boolean = false) {
        if (seriesId.isEmpty()) return
        // 切集准备期：currentPos 已指向新集，但播放器里还挂着上一集的 MediaItem，
        // 此刻读到的位置属于旧集，写进去会污染新集的续播点。等新集 startPlayback
        // 之后再记（那时 loadedPos 才更新为 currentPos）。
        if (loadedPos != currentPos) return
        val now = System.currentTimeMillis()
        if (!force && now - lastHistoryWrite < HISTORY_WRITE_INTERVAL_MS) return
        val p = player
        // 读位置（prepare 未完成时 duration<=0，读作 0 表示"本次拿不到有效位置"）
        var posMs = try {
            if (p != null && p.duration > 0) p.currentPosition else 0L
        } catch (_: Exception) {
            0L
        }
        // ⚠️ 接近片尾的位置一律不写入历史。否则该位置会成为下次的续播点，
        // 用户再进这集就被 seek 到片尾 → 立刻 STATE_ENDED → 自动跳下一集，
        // 而下一集同样留下片尾位置 → 连环跳集（用户反馈的恶性 bug）。
        // 这里"直接 return 不写"而非写 0：record() 对 <=0 是"保留旧值"语义，
        // 写 0 清不掉，反而可能把更早的有效续播点保留下来造成误解。
        if (posMs > 0) {
            val dur = try { p?.duration ?: 0L } catch (_: Exception) { 0L }
            if (dur > 0 && posMs >= dur - END_TOLERANCE_MS) {
                lastHistoryWrite = now
                return
            }
        }
        lastHistoryWrite = now
        try {
            App.watchHistory.record(seriesId, title, cover, currentEpisode(), posMs)
        } catch (e: Exception) {
            AppLog.e("PlayerActivity", "写历史失败", e)
        }
    }

    private fun updateEpisodeInfo() {
        val total = vidList.size
        var text = if (total > 0) "$title · 第 ${currentEpisode()} / $total 集" else title
        // 倍速角标：倍速往往是很久以前在菜单里切的，用户早忘了。2.0x 下每集壁钟
        // 只有一半（线上 VIDAA_TV 2.0.6 就是这个状态），用户会误以为「每集都快进着跳走」。
        val speed = SPEEDS[speedIndex]
        if (speed != 1.0f) text += " · " + speed + "x 倍速"
        episodeInfo.text = text
    }

    private fun releasePlayer() {
        player?.let {
            try { it.stop() } catch (_: Exception) {}
            try { it.clearMediaItems() } catch (_: Exception) {}
        }
        activeClearFile = null
    }

    /**
     * 删除 cacheDir 下 clear_ 前缀的明文临时文件。
     * @param keep 需保留的 vid 集合（当前集与预加载窗口）；为 null 时全清。
     *
     * 文件名形态：`clear_<vid>_<档位>.mp4`（档位 auto/auto720/480/720/1080/full，
     * 旧版还有 `clear_<vid>.mp4` 无档位形态）。这里统一剥离前缀/后缀与档位标记还原 vid。
     * 注意 keep 匹配的是 vid，不带档位——同 vid 的其它档位文件也会被清，
     * 这正是想要的（切档后旧档缓存就该删）。
     */
    private fun cleanupClearFiles(keep: Set<String?>? = null) {
        val tags = arrayOf("_auto720", "_auto", "_480", "_720", "_1080", "_full")
        // 全清模式（onDestroy）只扫陈旧临时件：正在写的 `.part`/`.remux` 不动。
        // 线上（ChangHong 2.1.8、VIDAA 2.1.6）多处「重封装产物丢失: *.remux.*.part」
        // 就是这里干的——退出播放页时 onDestroy 全清，把另一个 PlayerActivity 实例
        // （或本实例尚未收尾的下载线程，scope.cancel 打不断阻塞 IO）正在 remux 的
        // 临时文件删掉，rename 落空直接抛错，白下一次。
        val tempGraceUntil = System.currentTimeMillis() - TEMP_FILE_GRACE_MS
        try {
            cacheDir.listFiles()?.forEach { f ->
                if (!f.name.startsWith("clear_")) return@forEach
                if (!f.name.endsWith(".mp4")) {
                    // 在途临时件：够新就别碰（downloadAndPrepare 的 finally 负责删；
                    // 陈旧残留超过宽限期才由这里回收）
                    if (f.lastModified() > tempGraceUntil) return@forEach
                    if (keep != null) return@forEach
                    f.delete()
                    return@forEach
                }
                if (keep != null) {
                    var name = f.name.removePrefix("clear_").removeSuffix(".mp4")
                    for (t in tags) name = name.removeSuffix(t)
                    if (keep.contains(name)) return@forEach
                }
                f.delete()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 只删除指定 vid 的明文缓存文件（各档位 + 旧版无档位形态），其余 vid 不动（D-04）。
     *
     * 文件名形态：`clear_<vid>_<档位>.mp4`，旧版还有 `clear_<vid>.mp4`。
     * 这里按第一个 `_` 切出 vid 精确匹配——不能用前缀匹配，否则 vid=123 会把
     * vid=1234 的文件也误删。
     */
    private fun clearVidCacheFiles(vid: String?) {
        if (vid.isNullOrEmpty()) return
        try {
            cacheDir.listFiles()?.forEach { f ->
                val n = f.name
                if (!n.startsWith("clear_") || !n.endsWith(".mp4")) return@forEach
                val rest = n.removePrefix("clear_").removeSuffix(".mp4")
                val sep = rest.indexOf('_')
                val fileVid = if (sep < 0) rest else rest.substring(0, sep)
                if (fileVid == vid) f.delete()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 失败退出：展示错误面板，并打一条 state=fail 的取流归因总账（reason 为机器可读的失败档位）。
     * 同一集若已打过终结总账（hgEpisodeActive=false），这里不会再重复打。
     */
    private fun showError(message: String, canRetry: Boolean = false, reason: String = "error") {
        emitHgPlaySummary("fail", reason)
        errorText.text = getString(R.string.play_error, message)
        errorPanel.visibility = View.VISIBLE
        errorRetry.visibility = if (canRetry) View.VISIBLE else View.GONE
        showControls()
    }

    /**
     * 失败提示上的「重试」：直接重播当前内容。
     *
     * 手机端点击按钮，电视端点击画面或按确定键；按钮不参与焦点导航，
     * 上下键切集等语义保持不变。
     */
    private fun retryPlayback() {
        if (isFinishing || isDestroyed ||
                errorPanel.visibility != View.VISIBLE ||
                errorRetry.visibility != View.VISIBLE) {
            return
        }
        errorPanel.visibility = View.GONE
        errorRetry.visibility = View.GONE
        playCurrent()
    }

    /* ==================== 覆盖层显示 ==================== */

    /**
     * 显示顶部信息条 + 底部进度条（都不是焦点控件，不会抢焦点）。
     *
     * 用户诉求：边栏**只在暂停或拖动进度条时**出现，播放中不再弹出。
     * 这里改成「常驻」语义：暂停态保持可见，直到恢复播放（onIsPlayingChanged
     * 里统一收起）；拖动进度条期间由 tracking 保活，松手恢复播放即收。
     */
    private fun showControls() {
        topBar.visibility = View.VISIBLE
        controlBar.visibility = View.VISIBLE
        // 顶栏时钟：显示边栏时对齐一次，避免停在上一分钟
        clockTick.run()
        // ⚠️ 这里绝不能把焦点交给任何边栏控件（曾试过暂停时把焦点给「菜单」按钮）：
        // 按键先派发给视图树再轮到 Activity.onKeyDown，焦点一旦落在按钮上——
        // ① 确定键触发按钮 click（打开菜单）而不是「继续播放」；
        // ② 左右键被 ViewRootImpl 的焦点搜索消费，长按快进/快退直接失效。
        // 播放页按键语义全部由 onKeyDown 处理，焦点必须始终留在隐形锚点。
        // 无菜单键的遥控器走 KEYCODE_MENU（onKeyDown 已接管），按钮仅供指针/触屏点击。
        updateProgressText()
        // 播放中的调用（如快进提示）不应让边栏长驻：仍挂自动隐藏。
        if (player?.isPlaying == true) {
            handler.removeCallbacks(hideControlsRunnable)
            handler.postDelayed(hideControlsRunnable, 3000)
        }
    }

    private val hideControlsRunnable = Runnable {
        // 暂停/拖动期间边栏必须常驻；到点时若还在拖动则不隐藏（tracking 保活）。
        if (tracking) return@Runnable
        if (player?.isPlaying == false) return@Runnable
        topBar.visibility = View.GONE
        controlBar.visibility = View.GONE
    }

    /** 居中短暂提示（快进/快退/切集/开关状态）。 */
    private fun toast(msg: String) {
        toastHint.text = msg
        toastHint.visibility = View.VISIBLE
        handler.removeCallbacks(hideToastRunnable)
        handler.postDelayed(hideToastRunnable, 1200)
    }

    private val hideToastRunnable = Runnable { toastHint.visibility = View.GONE }

    private fun updateProgressText() {
        val p = player ?: return
        val dur = p.duration
        val pos = p.currentPosition
        positionText.text = formatMs(pos)
        durationText.text = if (dur > 0) formatMs(dur) else "--:--"
    }

    private fun formatMs(ms: Long): String {
        if (ms <= 0) return "00:00"
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    /** dp → px（选集弹窗动态建格子用）。 */
    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density + 0.5f).toInt()

    /* ==================== 菜单 ==================== */

    private fun toggleMenu() {
        if (menuPanel.visibility == View.VISIBLE) {
            hideMenu()
        } else {
            showMenu()
        }
    }

    private fun showMenu() {
        menuPanel.visibility = View.VISIBLE
        fitMenuPanel()
        updateAspectLabel()
        updateRotateLabel()
        updateQualityLabel()
        updateSpeedLabel()
        updateDanmakuLabel()
        updateDanmakuSizeLabel()
        updateDanmakuAreaLabel()
        updateDecoderLabel()
        updateFavoriteLabel()
        // 触屏设备不抢焦点，避免菜单首项出现红框高亮（TV 需焦点才能用遥控器选择）
        if (UiScale.isTv(this)) menuFill.post { menuFill.requestFocus() }
    }

    /**
     * 手机横屏（翻转看横版画幅短剧）时屏幕高度只剩约 390dp，菜单十来项
     * （触控下限 48dp + 间距）约 600dp 会溢出到屏幕外，底部「退出播放」点不到。
     * 这里给面板限高到可用区域，让外层 ScrollView 承担滚动。
     *
     * 只在手机横屏生效：TV 是 1280×720dp 画布（面板约 540dp 放得下）、
     * 手机竖屏高度约 870dp，都无需限高，保持 wrap_content 与旧版行为一致。
     */
    private fun fitMenuPanel() {
        val lp = menuPanel.layoutParams as FrameLayout.LayoutParams
        val landscapePhone = !UiScale.isTv(this) &&
                resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        // 屏高(px) - 顶部 72dp - 底部留 12dp；下限 180dp 保证至少能看到几项
        val want = if (landscapePhone) {
            (resources.displayMetrics.heightPixels - dp(84)).coerceAtLeast(dp(180))
        } else FrameLayout.LayoutParams.WRAP_CONTENT
        if (lp.height != want) {
            lp.height = want
            menuPanel.layoutParams = lp
        }
    }

    /**
     * 翻转不改 configChanges 声明（manifest 已含 orientation|screenSize），
     * Activity 不重建、播放不中断，但面板尺寸要按新方向重新适配。
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (menuPanel.visibility == View.VISIBLE) fitMenuPanel()
        if (::epPickerRoot.isInitialized && epPickerRoot.visibility == View.VISIBLE) fitEpPanel()
    }

    /** 选集面板同样限高（手机横屏 20 格网格 + 控制行远超横屏高度）。 */
    private fun fitEpPanel() {
        val panel = findViewById<View>(R.id.ep_picker_panel)
        val lp = panel.layoutParams as FrameLayout.LayoutParams
        val landscapePhone = !UiScale.isTv(this) &&
                resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val want = if (landscapePhone) {
            (resources.displayMetrics.heightPixels - dp(16)).coerceAtLeast(dp(200))
        } else FrameLayout.LayoutParams.WRAP_CONTENT
        if (lp.height != want) {
            lp.height = want
            panel.layoutParams = lp
        }
    }

    private fun hideMenu() {
        menuPanel.visibility = View.GONE
        // 菜单隐藏后焦点会留在已 GONE 的按钮上，TV 上会导致"方向键全无反应"。
        // 把焦点交给隐形锚点：锚点不消费任何按键，全部按键仍走 Activity.onKeyDown。
        findViewById<View>(R.id.focus_anchor).post {
            try { findViewById<View>(R.id.focus_anchor).requestFocus() } catch (_: Exception) {}
        }
    }

    /* ==================== 起播 loading（无感切集） ==================== */

    /** loading 是否仍在等待显示（hideLoading 后置 false，防止延迟任务补弹） */
    private var loadingPending = false
    private val showLoadingRunnable = Runnable {
        if (loadingPending) { progress.visibility = View.VISIBLE; startSpinIfNeeded() }
    }
    private val hideLoadingRunnable = Runnable { hideLoading() }

    /** 起播开始：延迟 [LOADING_SHOW_DELAY_MS] 再显示转圈，快的切集全程不闪。 */
    /** 自己转：部分电视 ROM 上 ProgressBar 的 indeterminate 动画不执行，只剩一个静止白块。 */
    private fun startSpinIfNeeded() {
        if (spinAnimator != null) return
        val a = android.animation.ObjectAnimator.ofFloat(progress, View.ROTATION, 0f, 360f)
        a.duration = 900L
        a.repeatCount = android.animation.ValueAnimator.INFINITE
        a.interpolator = android.view.animation.LinearInterpolator()
        a.start()
        spinAnimator = a
    }

    private fun scheduleLoading(delayMs: Long = LOADING_SHOW_DELAY_MS) {
        loadingPending = true
        handler.removeCallbacks(showLoadingRunnable)
        handler.postDelayed(showLoadingRunnable, delayMs)
    }

    /** 出首帧 / 就绪 / 失败时收起转圈（幂等）。 */
    private fun hideLoading() {
        loadingPending = false
        handler.removeCallbacks(showLoadingRunnable)
        handler.removeCallbacks(hideLoadingRunnable)
        spinAnimator?.cancel()
        spinAnimator = null
        progress.rotation = 0f
        progress.visibility = View.GONE
    }

    /* ==================== 进度刷新（500ms） ==================== */

    /**
     * 播放停滞（画面冻住）看门狗。
     *
     * 线上证据（2026-11-24 ChangHong Android TV / Android 5.1 / 983MB / 2.1.8，
     * 用户报「自动连播进下一集卡住，要退出重进才能看」）：连播切到下一集后
     * 只出现一次 `首帧渲染`，之后**既没有 onPlayerError、也没有 STATE 变化、
     * 弹幕窗口请求也停在 window=0**——播放器彻底楔死，进度不再前进。
     * 同一集改走「现场取流+整集下载」重播则全程正常（ep5：14:28 命中缓存两次
     * 都卡死，14:34 重新下载从 30s 续播一路播完）。7 次「命中预加载缓存」切集
     * 卡死 4 次，全部走整集下载起播的一次都没卡。
     *
     * 两种停滞都要抓（各自独立的信号）：
     *  - 进度冻结：`isPlaying && STATE_READY` 却连续 [VIDEO_STALL_MS] 拿不到新的
     *    currentPosition——整条链路（含音频时钟）死了，这是本例的形态；
     *  - 仅画面冻结：进度在走但连续 [VIDEO_STALL_MS] 没有任何一帧渲染——即以前
     *    录屏看到的「同一帧重复、声音照走」。
     *
     * 自救分两级，代价从小到大；**不自动降清晰度、不碰帧率跟随**（2.1.7 那版
     * 被整体回退，本次只保留「发现卡住并救回来」这一件事）：
     *  1. 原地 seek：强制解码器 flush 重建，多数瞬时楔死这一步就够；
     *  2. 再次停滞：弃用本集明文缓存 + 重建播放器重走取流——等价于替用户做
     *     「退出重进」，也正是线上唯一被验证有效的恢复手段。
     * 每集最多重建 [STALL_MAX_REBUILDS] 次，超限不再动（源本身坏掉时避免无限重建闪屏）。
     */
    private fun checkVideoStall(p: ExoPlayer) {
        if (HG_STALL_FIX) checkVideoStallFixed(p) else checkVideoStallLegacy(p)
    }

    /** 旧判定（[HG_STALL_FIX] = false 时的回滚路径），行为与 2.1.6.4 完全一致。 */
    private fun checkVideoStallLegacy(p: ExoPlayer) {
        val now = System.currentTimeMillis()
        val pos = try { p.currentPosition } catch (_: Exception) { stallSamplePos }
        // 暂停 / 缓冲 / 拖动进度条 / 切集准备期：画面与进度本来就不该动，重置基准
        if (!p.isPlaying || p.playbackState != Player.STATE_READY) {
            lastVideoFrameAt = now
            stallSamplePos = pos
            stallSampleAt = now
            return
        }
        if (lastVideoFrameAt == 0L) lastVideoFrameAt = now
        if (stallSampleAt == 0L) stallSampleAt = now
        if (pos != stallSamplePos) {
            stallSamplePos = pos
            stallSampleAt = now
        }

        val frameFrozenMs = now - lastVideoFrameAt
        val posFrozenMs = now - stallSampleAt
        if (frameFrozenMs < VIDEO_STALL_MS && posFrozenMs < VIDEO_STALL_MS) return
        val hard = posFrozenMs >= VIDEO_STALL_MS
        // 仅画面停滞的处置是「降一档重建」，代价小、间隔短一点收敛更快；
        // 整体冻结要清缓存+重建取流，保持长间隔避免连环重建。
        val recoverGap = if (hard) STALL_RECOVER_GAP_MS else STALL_FRAME_GAP_MS
        if (now - lastStallRecoverAt < recoverGap) return

        lastStallRecoverAt = now
        stallRecoveries++
        AppLog.d("PlayerActivity", "画面停滞 帧停=" + frameFrozenMs + "ms 进度停=" + posFrozenMs
                + "ms 位置=" + pos + " 解码器=" + lastDecoderName + " 硬解=" + !softDecoding
                + " 类型=" + (if (hard) "整体冻结" else "仅画面")
                + " 第" + stallRecoveries + "次自救" + playbackTag())
        // 基准跟着重置，否则下一次 500ms 轮询立刻又判一遍停滞
        lastVideoFrameAt = now
        stallSampleAt = now

        if (!STALL_RESCUE_ENABLED) {
            return
        }

        // 仅画面停滞＝解码器喂不上帧（进度/声音都在走）。这不是流坏了，重建同档只会
        // 再卡一次（2.2.4 v5 只下发 encrypted HEVC 后尤其明显），自动档下直接降一档：
        // 1080→720→480，480 以下不再降（已无算力收益）。用户手动选档时不干预。
        if (STALL_AUTO_DOWNGRADE && !hard && qualityIndex == QUALITY_AUTO) {
            // 实际正在播的档（服务端可能无视上限回更高的档，此时以实际档为基准）
            val actual = currentVariantHeight
            val tierNow = if (actual > 0) actual else stallCapHeight
            if (tierNow > 0) {
                // 优先挑「本集真实下发过的」下一档；拿不到就按常见档位递减
                val next = availableHeights.filter { it in 1 until tierNow }
                        .maxOrNull() ?: nextTierDown(tierNow)
                // 只允许往「比历史上限更低」的方向降：服务端不听上限时避免原地循环重建
                val floor = if (stallCapHeight > 0) stallCapHeight else Int.MAX_VALUE
                if (next in 1 until minOf(tierNow, floor)) {
                    stallCapHeight = next
                    AppLog.d("PlayerActivity", "仅画面停滞→自动降档 " + tierNow + "P→" + next
                            + "P" + playbackTag())
                    toast("画面卡顿，已自动降到 " + next + "P")
                    try { recordHistory(force = true) } catch (_: Exception) {}
                    stallRecoveries = 0
                    stallRebuilds = 0
                    rebuildPlayer()
                    return
                }
            }
        }

        if (stallRecoveries >= 2) {
            // 反复停滞＝解码器长期喂不上帧。HEVC 在 32 位/partial 硬解机型
            // （mipad/Tegra K1）上就是这种形态：声音照走、画面停住、重启才好。
            // 按「停滞超阈值」计入持久否决，避免每次冷启动再踩一遍。
            noteHevcDecodeFailure("stall:" + frameFrozenMs + "ms:" + lastDecoderName)
            if (stallRebuilds >= STALL_MAX_REBUILDS) {
                AppLog.d("PlayerActivity", "画面反复停滞，已重建 " + stallRebuilds + " 次，停止自救")
                return
            }
            stallRebuilds++
            stallRecoveries = 0
            // 先落盘当前进度，重建后靠历史续播接回原位置（rebuildPlayer 走的这条链路）
            try { recordHistory(force = true) } catch (_: Exception) {}
            // 弃用本集明文缓存：线上卡死全部发生在「命中预加载缓存」的件上，
            // 现场重新取流+下载是验证过的有效恢复路径
            clearVidCacheFiles(vidList.getOrNull(currentPos))
            toast("画面卡住，正在重新连接")
            rebuildPlayer()
            return
        }
        // 轻量重同步：原地 seek 触发解码器 flush 重建
        try {
            p.seekTo(pos)
        } catch (_: Exception) {
        }
    }

    /**
     * 修复版停滞判定（[HG_STALL_FIX] = true 时生效），相对 [checkVideoStallLegacy] 只改「判定」，
     * 不改「看什么信号」：
     *
     * 1. **不该有帧的时段一律不算停滞**：拖动、切集、首帧未到、解码器/画幅刚重建、自救静默期
     *    都重置基准。旧实现只判「暂停 / 非 READY」，于是换档、首播升级（720P→1080P 切回高清）、
     *    seek 之后的 1~2s 正常空窗会被 1s 阈值判成停滞——applog-old2 首帧渲染后 1.76s 就报了
     *    一次「帧停=1341ms 类型=仅画面」，紧接着同一集又渲染了一次 1080x1920 首帧，正好复现。
     * 2. **「仅画面」要 4s（[HG_STALL_FRAME_MS]）才动，或位置前进下连续两次确认**：500ms 采样
     *    很容易落在「刚丢完一批帧、下一批还没上屏」的瞬间，1.0x/1.5x 都一样。
     * 3. **位置不走就不算「仅画面」**：进度也冻住说明是整体卡死，走 hard 分支（同样放宽到
     *    [HG_STALL_HARD_MS]），不在缓冲/起播尾巴里抢跑做动作；真在缓冲（isLoading）再给
     *    [HG_BUFFER_GRACE_MS] 宽限，慢网不被当成死锁。
     *
     * 动作交给 [escalateStall]（递进式、每级一次），不再「每 6s 重新数一次自救次数」。
     */
    private fun checkVideoStallFixed(p: ExoPlayer) {
        val now = System.currentTimeMillis()
        val pos = try { p.currentPosition } catch (_: Exception) { stallSamplePos }
        // ① 本来就不该有帧的时段
        if (!p.isPlaying || p.playbackState != Player.STATE_READY
                || tracking || switchingEpisode
                || (!firstFrameRendered && videoFrameSeq == 0L)
                || now - videoPipelineRebuiltAt < HG_WARMUP_MS
                || now < stallQuietUntil) {
            lastVideoFrameAt = now
            stallSamplePos = pos
            stallSampleAt = now
            stallFrameConfirm = 0
            return
        }
        if (lastVideoFrameAt == 0L) lastVideoFrameAt = now
        if (stallSampleAt == 0L) stallSampleAt = now
        if (pos != stallSamplePos) {
            stallSamplePos = pos
            stallSampleAt = now
        }

        val frameFrozenMs = now - lastVideoFrameAt
        val posFrozenMs = now - stallSampleAt
        // ② 整体冻结（进度也不走）
        val hard = posFrozenMs >= HG_STALL_HARD_MS
        if (!hard && frameFrozenMs < HG_STALL_FRAME_MS) {
            stallFrameConfirm = 0
            return
        }
        // 真在缓冲（isLoading）时进度停是正常的：给 8s，慢网别当死锁
        if (hard && p.isLoading && posFrozenMs < HG_BUFFER_GRACE_MS) return
        // ③ 「仅画面」：位置必须真的在前进，且连续两次采样都冻住才动作
        if (!hard) {
            if (pos <= stallFrameConfirmPos) return
            if (stallFrameConfirm == 0) {
                stallFrameConfirm = 1
                stallFrameConfirmPos = pos
                return
            }
            stallFrameConfirm++
            if (stallFrameConfirm < HG_FRAME_CONFIRM_SAMPLES) return
        }
        stallFrameConfirm = 0

        val cause = "帧停=${frameFrozenMs}ms 进度停=${posFrozenMs}ms 位置=$pos" +
                " 解码器=$lastDecoderName 硬解=${!decoderSoft && !softDecoding}" +
                " 档=${currentVariantHeight}P 类型=${if (hard) "整体冻结" else "仅画面"}"
        escalateStall(p, cause, hard)
    }

    /**
     * 递进式自救：**每级只做一次**，做不动就跳下一级，4 级走完就彻底停手。
     *
     *  1. `decoder-reinit`：摘掉再挂回输出 Surface。Media3 看到 Surface 变化会重配渲染器，
     *     等价于在同集内重建解码器，但保留取流/解密缓存，代价最小；
     *  2. `tier-down-…`：降一档（只在「自动」清晰度下做，用户显式选的档不悄悄降）；
     *  3. `soft-decode`：切软解并重建播放器，绕开楔死的厂商 OMX 硬解；
     *  4. `surface-rebuild`：换一块全新的 SurfaceView 再重建播放器——旧 Surface 的
     *     BufferQueue 被解码器写坏时，复用同一块 Surface 重建也会继续黑屏。
     *
     * 旧实现（[checkVideoStallLegacy]）的形态是「第 1 次原地 seek、第 2 次才重建播放器」，
     * 而 `STALL_RESCUE_ENABLED=false` 时**一个动作都不做**，只在 6s 间隔里反复打日志：
     * applog2 第 1 集 720P 连打 8 条、42 秒画面全程冻着，就是这么来的。
     */
    private fun escalateStall(p: ExoPlayer, cause: String, hard: Boolean) {
        if (stallGaveUp) return
        if (stallLadderStep >= HG_LADDER_STEPS) {
            stallGaveUp = true
            AppLog.d("PlayerActivity", "HgStallFix action=give-up cause=" + cause + playbackTag())
            return
        }
        val now = System.currentTimeMillis()
        lastStallRecoverAt = now
        stallRecoveries++
        var action = "none"
        while (stallLadderStep < HG_LADDER_STEPS) {
            when (stallLadderStep) {
                0 -> {
                    stallLadderStep = 1
                    action = "decoder-reinit"
                    reinitVideoDecoder()
                    break
                }
                1 -> {
                    stallLadderStep = 2
                    val next = stallTierDown()
                    if (next > 0) {
                        action = "tier-down-" + currentVariantHeight + "P-to-" + next + "P"
                        applyStallTierDown(next)
                        break
                    }
                }
                2 -> {
                    stallLadderStep = 3
                    if (!decoderSoft && softDecodeViable()) {
                        action = "soft-decode"
                        applyStallSoftDecode()
                        break
                    }
                }
                else -> {
                    stallLadderStep = HG_LADDER_STEPS
                    if (!stallSurfaceSwapped) {
                        action = "surface-rebuild"
                        applyStallSurfaceRebuild()
                    }
                    break
                }
            }
        }
        // 动作之后给新解码器出首帧的时间：这段静默期里判定直接短路，避免「自救→立刻又判停滞」
        stallQuietUntil = now + if (hard) HG_HARD_QUIET_MS else HG_QUIET_MS
        videoPipelineRebuiltAt = now
        lastVideoFrameAt = now
        stallSampleAt = now
        stallSamplePos = try { p.currentPosition } catch (_: Exception) { stallSamplePos }
        stallFrameConfirm = 0
        AppLog.d("PlayerActivity", "HgStallFix action=" + action + " cause=" + cause
                + " level=" + stallLadderStep + playbackTag())
    }

    /**
     * 第 1 级：摘掉再挂回输出 Surface，让渲染器重配解码器（保留取流与解密缓存）。
     * 挂回延后 [HG_SURFACE_REATTACH_DELAY_MS]：立刻挂回时 Media3 可能把两次 Surface 变化
     * 合并成一次空操作，解码器反而不会真的重建。
     */
    private fun reinitVideoDecoder() {
        val p = player ?: return
        try { p.setVideoSurfaceView(null) } catch (_: Exception) {}
        handler.postDelayed({
            val q = player ?: return@postDelayed
            if (isFinishing || isDestroyed) return@postDelayed
            try {
                q.setVideoSurfaceView(surfaceView)
                q.playWhenReady = true
            } catch (_: Exception) {
            }
        }, HG_SURFACE_REATTACH_DELAY_MS)
    }

    /**
     * 停滞降档的目标档：只在「自动」清晰度下生效（与 [softCapActive] 同款约定——
     * 480/720/1080/原画是用户显式选择，必须尊重）。不适用时返回 0，由 [escalateStall] 跳到下一级。
     */
    private fun stallTierDown(): Int {
        if (qualityIndex != QUALITY_AUTO) return 0
        val tierNow = if (currentVariantHeight > 0) currentVariantHeight else maxVariantHeight()
        if (tierNow <= 0) return 0
        // 优先挑「本集真实下发过的」下一档；拿不到就按服务端常见档位递减
        val next = availableHeights.filter { it in 1 until tierNow }.maxOrNull()
                ?: nextTierDown(tierNow)
        val floor = if (stallCapHeight > 0) stallCapHeight else Int.MAX_VALUE
        if (next !in 1 until minOf(tierNow, floor)) return 0
        return next
    }

    /** 第 2 级：降一档并重建播放器（等价于旧实现里 STALL_AUTO_DOWNGRADE 的那条路）。 */
    private fun applyStallTierDown(next: Int) {
        stallCapHeight = next
        toast("画面卡顿，已自动降到 " + next + "P")
        try { recordHistory(force = true) } catch (_: Exception) {}
        rebuildPlayer()
    }

    /** 第 3 级：切软解并重建播放器（状态与持久化跟菜单 [cycleDecoder] 完全一致）。 */
    private fun applyStallSoftDecode() {
        decoderSoft = true
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putBoolean(PREF_DECODER_SOFT, true).apply()
        softDecoding = false
        updateDecoderLabel()
        updateQualityLabel()
        updateSpeedLabel()
        val label = getString(R.string.menu_decoder_soft)
        toast(getString(R.string.menu_decoder_switched, label))
        try { recordHistory(force = true) } catch (_: Exception) {}
        rebuildPlayer()
    }

    /** 第 4 级：换一块全新的 SurfaceView 再重建播放器。 */
    private fun applyStallSurfaceRebuild() {
        replaceSurfaceView()
        try { recordHistory(force = true) } catch (_: Exception) {}
        rebuildPlayer()
    }

    /**
     * 把 [surfaceView] 换成全新实例：厂商解码器楔死时，那块 Surface 的 BufferQueue 可能已经
     * 「解码器侧还占着、App 侧再也收不到帧」，此时复用同一块 Surface 重建播放器照样黑屏。
     * 替换后字段指向新实例，后续 [buildPlayer]/[rebuildPlayer] 的 setVideoSurfaceView
     * 与生命周期回调都自动跟到新 Surface。
     */
    private fun replaceSurfaceView() {
        val parent = surfaceView.parent as? android.view.ViewGroup ?: return
        val lp = surfaceView.layoutParams
        parent.removeView(surfaceView)
        val fresh = SurfaceView(this)
        fresh.layoutParams = lp
        fresh.isClickable = true
        fresh.setOnClickListener { onSurfaceTap() }
        parent.addView(fresh, 0)
        surfaceView = fresh
    }

    /** 画面点击（点暂停 / 收菜单 / 错误态重播）：换过 SurfaceView 之后同样要能用。 */
    private fun onSurfaceTap() {
        when {
            menuPanel.visibility == View.VISIBLE -> hideMenu()
            errorPanel.visibility == View.VISIBLE && errorRetry.visibility == View.VISIBLE ->
                retryPlayback()
            else -> togglePlayPause()
        }
    }

    private val progressRunnable = object : Runnable {
        override fun run() {
            val p = player
            // 切集准备期播放器里仍是上一集的内容：进度/弹幕/历史都不能按新集算，
            // 等 STATE_READY 复位 switchingEpisode 后自然恢复。
            if (p != null && !tracking && !switchingEpisode) {
                val dur = p.duration
                val pos = p.currentPosition
                if (dur > 0) {
                    seekBar.max = 1000
                    seekBar.progress = (pos * 1000 / dur).toInt()
                    updateProgressText()
                    // 兜底预取：正常在 STATE_READY 就已经开始预取，这里只在
                    // 之前那轮预取被切集取消/失败时补跑（窗口内有缺就补）。
                    // 放在这里而非弹幕函数内，避免「关闭弹幕导致预加载一并失效」。
                    if (pos >= dur / 5) {
                        if (feedIds != null) prefetchFeedNext() else prefetchNext()
                    }
                }
                updateDanmaku(p, pos, dur)
                // 周期性落盘进度（节流 10s），保证异常退出也不丢进度
                recordHistory(force = false)
                // 画面/进度冻住（线上 ChangHong 连播切集后卡死）→ 分级自救，见 [checkVideoStall]
                checkVideoStall(p)
            }
            handler.postDelayed(this, 500)
        }
    }

    /* ==================== 按键 ==================== */

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // 选集弹窗展开时：返回/菜单关闭，其余方向键+确定交给系统做焦点导航
        if (epPickerRoot.visibility == View.VISIBLE) {
            when (keyCode) {
                KeyEvent.KEYCODE_MENU -> { closeEpisodePicker(); return true }
                KeyEvent.KEYCODE_BACK -> { closeEpisodePicker(); return true }
                else -> return super.onKeyDown(keyCode, event)
            }
        }
        // 菜单展开时：只接管菜单键/返回键，方向键留给系统做焦点导航
        if (menuPanel.visibility == View.VISIBLE) {
            when (keyCode) {
                KeyEvent.KEYCODE_MENU -> { hideMenu(); return true }
                KeyEvent.KEYCODE_BACK -> { hideMenu(); return true }
                else -> return super.onKeyDown(keyCode, event)
            }
        }

        // 失败提示带「重试」时：遥控器确定键直接重播（错误态下确定键本来的
        // 「暂停/继续」没有意义）。按钮不参与焦点导航，上下键切集等语义保持不变。
        if (errorPanel.visibility == View.VISIBLE && errorRetry.visibility == View.VISIBLE) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    retryPlayback()
                    return true
                }
            }
        }

        when (keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                // 手机：单击返回直接退出（手机常见交互）；TV：双击退出，与电视应用一致。
                if (UiScale.isTv(this)) onBackPressed2x() else finish()
                return true
            }
            KeyEvent.KEYCODE_MENU -> {
                showMenu()
                return true
            }
            // 遥控器确定键：直接暂停/继续播放（用户诉求）
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                togglePlayPause()
                return true
            }
            // 左右键：快退 / 快进。长按会持续收到 repeatCount>0 的重复事件，
            // 步长随按住时长线性放大（15s → 30s → 45s …），实现"长按叠加时长"。
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                quickSeek(-1, event.repeatCount)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                quickSeek(1, event.repeatCount)
                return true
            }
            // 上下键：普通模式 = 上一集 / 下一集；刷短剧模式 = 上一部 / 下一部（换剧）。
            // feed 内同剧的集切换交给自动连播与选集弹窗——进 feed 时的提示语
            // （「↑↓ 上下换剧」）与字段注释都是这个语义，旧实现却先在本剧内换集，
            // 用户按半天才能跳到下一部，已按反馈修正。
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_CHANNEL_UP -> {
                if (feedMode()) {
                    feedSwitch(-1)
                } else if (currentPos > 0) {
                    switchEpisode(currentPos - 1)
                } else {
                    toast(getString(R.string.first_episode))
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                if (feedMode()) {
                    feedSwitch(1)
                } else if (currentPos + 1 < vidList.size) {
                    switchEpisode(currentPos + 1)
                } else {
                    toast(getString(R.string.last_episode))
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                player?.pause()
                recordHistory(force = true)
                showControls()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                // 切集准备期不允许把上一集续播起来
                if (!switchingEpisode) {
                    player?.play()
                    // 恢复播放：立即收起边栏（onIsPlayingChanged 也会兜一遍）
                    hideControlsNow()
                }
                return true
            }
            else -> {
                // 其余按键（含未知键）不再弹边栏：用户诉求是只有暂停/拖进度条才显示。
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    /** 立即隐藏边栏（恢复播放时调用，不等自动隐藏定时器）。 */
    private fun hideControlsNow() {
        handler.removeCallbacks(hideControlsRunnable)
        if (!tracking) {
            topBar.visibility = View.GONE
            controlBar.visibility = View.GONE
        }
    }

    /**
     * 快进/快退。
     * @param dir -1 快退，+1 快进
     * @param repeatCount 系统长按重复计数；0 表示首次按下，步长取设置页的 seek_step（默认 15s）；
     *                    每次重复步长递增一个基础步长，让长按越久跳得越多。
     */
    private fun quickSeek(dir: Int, repeatCount: Int) {
        val p = player ?: return
        // 切集准备期：播放器里还是上一集，快进快退不该作用在旧集上
        if (switchingEpisode) return
        val dur = p.duration
        if (dur <= 0) return
        // 用户已手动操作进度：作废待执行的续播 seek，避免 STATE_READY 回调
        // 把用户刚拖到的位置又覆盖回续播点（READY 晚于按键到达的竞态）。
        pendingResumeMs = 0L
        val step = seekStepMs * (1 + repeatCount.coerceAtMost(MAX_SEEK_REPEAT).toLong())
        val target = (p.currentPosition + dir * step).coerceIn(0L, dur)
        p.seekTo(target)
        skipSeekGroup(playGen)
        danmakuView.setPositionMs(target)
        recordHistory(force = true)
        // 快进/快退 = 遥控器上的「拉进度条」：短暂显示边栏（播放中 3 秒后自动收起），
        // 让用户看清落点；不按暂停/快进时边栏保持隐藏。
        showControls()
        toast(if (dir > 0) getString(R.string.seek_forward, (step / 1000).toString() + "s")
        else getString(R.string.seek_backward, (step / 1000).toString() + "s"))
    }

    /**
     * 位置发生大幅跳变（快进快退 / 拖动进度条）后同步附属状态。
     *
     * ① 重置弹幕游标链：旧链位置与跳转后位置错位，须从新位置种子 cursor 重建（不清画面，由 setPositionMs 重基准）。
     * ② 弹幕视图重基准在途弹幕（DanmakuView.setPositionMs 内部会识别位置跳变）。
     * ③ 落盘一次历史，避免跳转后立刻退出丢失进度。
     */
    private fun skipSeekGroup(gen: Int) {
        if (gen != playGen) return
        resetDanmakuChain(player?.currentPosition ?: 0L, clearView = false)
    }

    /* ==================== 退出 ==================== */

    /**
     * 双击返回退出：第一次按给出提示，[EXIT_INTERVAL_MS] 内再按一次才真正退出。
     * 与主流电视应用（爱奇艺/腾讯视频 TV 版等）一致，避免「按一下返回就退出」的误操作。
     */
    private fun onBackPressed2x() {
        val now = System.currentTimeMillis()
        if (now - lastBackPressed < EXIT_INTERVAL_MS) {
            finish()
        } else {
            lastBackPressed = now
            toast(getString(R.string.press_again_to_exit))
        }
    }

    /**
     * 退出确认对话框（仅菜单里的「退出播放」入口使用）。
     *
     * 返回键不走这里（手机单击 / TV 双击退出）。原设 cancelable(false) 导致部分 TV ROM 上
     * 对话框按钮无初始焦点时返回键被吞，用户被困在播放页；保持 cancelable(true) 并在
     * onShow 显式聚焦「继续播放」。
     */
    /* ==================== 选集弹窗 ==================== */

    /** 每页集数：5 列 × 4 行 = 20（与参考图一致）。 */
    private val EP_PAGE_SIZE = 20
    private val EP_COLUMNS = 5

    /** 打开选集弹窗：定位到当前集所在页，暂停播放并抢焦点。 */
    private fun openEpisodePicker() {
        if (vidList.isEmpty()) return
        hideMenu()
        // 弹窗是独立焦点域：打开时暂停，避免用户在选集时声音继续
        tracking = false
        val p = player
        p?.pause()
        // 当前集所在页起始下标
        epGroupStart = (currentPos / EP_PAGE_SIZE) * EP_PAGE_SIZE
        buildEpisodeGrid()
        epPickerRoot.visibility = View.VISIBLE
        // 手机横屏时面板内容高于屏幕：限高后由 ScrollView 滚动（竖屏/TV 不限）
        fitEpPanel()
        // 焦点落到当前集格子（若在本页），否则落到网格第一个
        epGrid.post {
            val cur = epCells.getOrNull(currentPos - epGroupStart)
            (cur ?: epCells.firstOrNull())?.requestFocus()
        }
    }

    private fun closeEpisodePicker() {
        epPickerRoot.visibility = View.GONE
        findViewById<View>(R.id.focus_anchor).post {
            try { findViewById<View>(R.id.focus_anchor).requestFocus() } catch (_: Exception) {}
        }
        showControls()
    }

    /** 生成/刷新网格：复用 epCells，填充当前页的集数按钮。 */
    private fun buildEpisodeGrid() {
        val total = vidList.size
        epPickerTitle.text = getString(R.string.ep_picker_title) + " / " +
                getString(R.string.ep_picker_subtitle, currentEpisode())
        val pageEnd = minOf(epGroupStart + EP_PAGE_SIZE, total)
        epPickerRange.text = getString(
                R.string.ep_picker_range,
                epGroupStart + 1, pageEnd, total)

        // 确保格子数量够一页
        while (epCells.size < EP_PAGE_SIZE) {
            val tv = TextView(this)
            tv.setTextColor(resources.getColor(R.color.text_primary))
            tv.textSize = 15f
            tv.gravity = android.view.Gravity.CENTER
            tv.background = resources.getDrawable(R.drawable.ep_cell_bg)
            tv.isFocusable = true
            // 手机触摸端不设 focusableInTouchMode（否则第一次点击只聚焦不切集）
            tv.isFocusableInTouchMode = UiScale.isTv(this)
            tv.isClickable = true
            val lp = GridLayout.LayoutParams()
            if (UiScale.isTv(this)) {
                lp.width = dp(90)
                // 靠 GridLayout columnCount=5 自动流式换行，格子固定宽，避免 weight 布局踩坑
            } else {
                // 手机竖屏：格子等宽填满面板（4 列），宽度交给列权重分配
                lp.width = 0
                lp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            }
            lp.height = dp(48)
            lp.setMargins(dp(4), dp(4), dp(4), dp(4))
            tv.layoutParams = lp
            epGrid.addView(tv)
            epCells.add(tv)
        }
        epGrid.removeAllViews()

        for (i in 0 until EP_PAGE_SIZE) {
            val tv = epCells[i]
            val idx = epGroupStart + i
            if (idx < total) {
                tv.text = (epList.getOrNull(idx) ?: (idx + 1)).toString()
                tv.visibility = View.VISIBLE
                // 当前集高亮（selected 态）
                tv.isSelected = (idx == currentPos)
                tv.setOnClickListener {
                    closeEpisodePicker()
                    switchEpisode(idx)
                }
            } else {
                tv.visibility = View.INVISIBLE
                tv.setOnClickListener(null)
            }
            epGrid.addView(tv)
        }
        // 上一组/下一组可用性
        epBtnPrev.isEnabled = epGroupStart > 0
        epBtnPrev.alpha = if (epGroupStart > 0) 1f else 0.4f
        epBtnNext.isEnabled = pageEnd < total
        epBtnNext.alpha = if (pageEnd < total) 1f else 0.4f
    }

    /** 切换上/下一页（组）。 */
    private fun switchEpGroup(dir: Int) {
        val total = vidList.size
        var start = epGroupStart + dir * EP_PAGE_SIZE
        if (start < 0) start = 0
        if (start >= total) start = (total - 1) / EP_PAGE_SIZE * EP_PAGE_SIZE
        if (start == epGroupStart) return
        epGroupStart = start
        buildEpisodeGrid()
        epCells.firstOrNull { it.visibility == View.VISIBLE }?.requestFocus()
    }

    /** 跳转集数：输入框弹窗，输入目标集号后按下标切集。 */
    private fun showJumpDialog() {
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_NUMBER
        input.hint = getString(R.string.ep_picker_jump_hint)
        val pad = dp(24)
        val container = FrameLayout(this)
        val lp = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        lp.setMargins(pad, dp(8), pad, 0)
        input.layoutParams = lp
        container.addView(input)
        val dialog = AlertDialog.Builder(this)
                .setTitle(R.string.ep_picker_jump)
                .setView(container)
                .setPositiveButton("跳转") { _, _ ->
                    val n = input.text.toString().toIntOrNull()
                    if (n != null) jumpToEpisode(n)
                }
                .setNegativeButton("取消", null)
                .create()
        dialog.setOnShowListener {
            try { input.requestFocus() } catch (_: Exception) {}
        }
        dialog.show()
    }

    /** 按集号（epList 里的显示值）跳转；找不到则提示。 */
    private fun jumpToEpisode(epNumber: Int) {
        val idx = epList.indexOf(epNumber).let {
            if (it >= 0) it else if (epNumber in 1..vidList.size) epNumber - 1 else -1
        }
        if (idx < 0 || idx >= vidList.size) {
            toast(getString(R.string.ep_picker_jump_invalid))
            return
        }
        closeEpisodePicker()
        switchEpisode(idx)
    }

    private fun showExitDialog() {
        tracking = false
        val p = player
        val wasPlaying = p?.isPlaying == true
        p?.pause()
        recordHistory(force = true)
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage("继续播放还是退出？")
            .setPositiveButton("继续播放") { _, _ ->
                if (wasPlaying) {
                    player?.play()
                    hideControlsNow()
                } else {
                    showControls()
                }
            }
            .setNegativeButton("退出播放") { _, _ -> finish() }
            .setCancelable(true)
            .create()
        // 返回键关闭对话框 = 取消退出：恢复播放，避免停在暂停态让用户以为卡死
        dialog.setOnCancelListener { if (wasPlaying) player?.play() }
        // TV 上部分 ROM 不给对话框按钮初始焦点，显示后显式聚焦「继续播放」
        dialog.setOnShowListener {
            try {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus()
            } catch (_: Exception) {
            }
        }
        dialog.show()
    }

    /* ==================== 生命周期 ==================== */

    override fun onStop() {
        super.onStop()
        // 用户反馈：按主页返回后后台还在出声音。Activity 不可见时必须暂停。
        // shouldBePlaying 记录「用户意图」，回前台据此决定是否自动续播——
        // 避免把用户手动暂停的播放强行续起。
        // 切集准备期播放器里还是上一集：本次 onStop 属于旧集，不落盘、不记恢复位。
        if (switchingEpisode) return
        shouldBePlaying = player?.isPlaying == true
        resumePosition = try {
            val p = player
            if (p != null && p.duration > 0) p.currentPosition.toInt() else 0
        } catch (_: Exception) {
            0
        }
        recordHistory(force = true)
        player?.pause()
    }

    override fun onResume() {
        super.onResume()
        // 顶栏时钟：回前台恢复整分刷新
        clockTick.run()
        val p = player ?: return
        // 切集准备期被切到后台：不做 seek/续播，等新集 STATE_READY 后自然起播
        if (switchingEpisode) return
        // 从后台/按主页返回后回前台：回到原位并仅在「用户意图是播放」时续播
        if (resumePosition > 0) {
            try {
                if (p.duration > 0) p.seekTo(resumePosition.toLong())
            } catch (_: Exception) {
            }
            resumePosition = 0
        }
        if (shouldBePlaying && p.playbackState != Player.STATE_IDLE) {
            p.play()
        }
    }

    override fun onPause() {
        super.onPause()
        // 离开页面停表，避免后台空转
        handler.removeCallbacks(clockTick)
        // 退出/切走前把进度落盘（onDestroy 不保证一定执行）
        recordHistory(force = true)
    }

    override fun onDestroy() {
        // 一次播放结束：先落取流总账（state=end），再关播放器；失败退出那条已在 showError 打过，
        // hgEpisodeActive 已置 false，这里不会重复打。
        emitHgPlaySummary("end", "exit")
        scope.cancel()
        handler.removeCallbacksAndMessages(null)
        recordHistory(force = true)
        try { player?.release() } catch (_: Exception) {}
        player = null
        cleanupClearFiles()
        super.onDestroy()
    }

    companion object {
        /** AV1（bytevc2）集「有声黑屏」的判定时限，见 [armAv1FirstFrameWatch]。 */
        private const val AV1_FIRST_FRAME_TIMEOUT_MS = 8000L

        /** 首播降档档位（像素高）：720P 体积约为 1080P 的 1/3。 */
        private const val STARTUP_CAP_HEIGHT = 720
        /** HEVC 解码器枚举缓存（MediaCodecList 查询实测 11ms，重建播放器不必重查） */
        private var hevcCandidatesCache: List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo>? = null

        /**
         * 低内存机 HEVC 分级软解放行（2026-12-29）。
         *
         * 【问题】线上老设备（MI PAD / 小米平板1，Tegra K1，2GB RAM，32 位包）播 HEVC
         * 失败，4 份日志里解码器 0 次初始化——硬解没起来，而三级自愈的软解兜底被
         * 「总内存 <3GB 一律拒绝」的门槛拦死，用户只看到黑屏/报错。
         *
         * 【取值依据】
         *  - 720p：[HEVC_LOWMEM_MAX_HEIGHT]。线上 Konka T963（Android 9）1080p HEVC 软解
         *    每 2~3 秒丢 50~80 帧（音画严重不同步），而低端 SoC（A15/A53 级 4 核）软解
         *    720p HEVC（约 1.5~2.5 Mbps）24~30fps 够用；且 1080p 的 hvcC 上下文 + 帧池
         *    在 2GB 机上直接触发 OOM（1994MB VIDAA 电视实测）。所以封顶 720p，
         *    1080p 及以上仍走旧逻辑（只有总内存 ≥3GB 才放行）。
         *  - 400MB：[HEVC_LOWMEM_MIN_FREE_MB]。软解一路要额外吃 hvcC 上下文、
         *    10 帧左右的 YUV420 帧池（720p 约 1.4MB/帧）与 media 缓冲；availMem 低于
         *    400MB 时低内存机的 lowmemorykiller 会先杀本进程，放行只会变成「放行后立刻
         *    被杀」的假成功。400MB 是「够撑起 720p 软解且留一档回收余量」的保守线。
         *  - 默认开：[HEVC_LOWMEM_SOFT_ENABLED]。这就是本次修复本身；置 false 只关掉
         *    「② 低内存分级放行」这一条（③ 仍与旧门槛等价），要完整回到旧行为请
         *    git revert 本次提交（回滚方式见 docs/qa/32bit/hevc-lowmem-soft.md）。
         */
        private const val HEVC_LOWMEM_SOFT_ENABLED = true

        /** 低内存分级放行的最大视频高度（像素）：720p，超出仍按旧逻辑判定。 */
        private const val HEVC_LOWMEM_MAX_HEIGHT = 720

        /** 低内存分级放行要求的最小可用内存（MB，ActivityManager.MemoryInfo.availMem，严格大于）。 */
        private const val HEVC_LOWMEM_MIN_FREE_MB = 400L

        /** HEVC 硬解能力探测缓存（null=未探测；与 [hevcCandidatesCache] 同源，省一次 ~11ms 查询）。 */
        private var hevcHwSupportCache: Boolean? = null

        /** 允许做高清升级的最低总内存（MB）：低端盒子升级只会更卡 */
        private const val BOOST_MIN_MEMORY_MB = 2048L

        // ===== 软解分级策略常量（改策略只动这一块，见 computeSoftDecodeTier） =====

        /**
         * 总开关。false = 完全恢复旧行为（RAM ≥3GB 才允许自动软解，否则直接报
         * decoder_hevc_soft_oom）。回滚方式：把这里改成 false 重新编译即可。
         */
        private const val SOFT_DECODE_TIERED_ENABLED = true
        /** 高档阈值（MB）：≥3GB 允许软解且不限高（现行为）。 */
        private const val SOFT_DECODE_RAM_HIGH_MB = 3L * 1024
        /** 中档阈值（MB）：2GB ≤ RAM < 3GB 允许软解，但强制 ≤[SOFT_DECODE_MID_MAX_HEIGHT]。 */
        private const val SOFT_DECODE_RAM_MID_MB = 2L * 1024
        /** 中档软解限高（像素高）：32 位 2GB 机只允许 720P 及以下。 */
        private const val SOFT_DECODE_MID_MAX_HEIGHT = 720
        /** 低档替代②（像素高）：H.264 变体也没有/仍失败时整体降到该档再试。 */
        private const val SOFT_DECODE_LOW_FALLBACK_HEIGHT = 480
        /** 低内存软解 LoadControl：最小缓冲 / 最大缓冲 / 起播缓冲 / 重缓冲（ms）。 */
        private const val SOFT_DECODE_LOW_BUFFER_MS = 5_000
        private const val SOFT_DECODE_LOW_BUFFER_MAX_MS = 15_000
        private const val SOFT_DECODE_LOW_BUFFER_FOR_PLAYBACK_MS = 1_000
        private const val SOFT_DECODE_LOW_BUFFER_FOR_REBUFFER_MS = 2_000
        /** 分级档位名（只用于日志取证，grep 稳定字符串）。 */
        private const val SOFT_DECODE_TIER_HIGH = "high"
        private const val SOFT_DECODE_TIER_MID = "mid"
        private const val SOFT_DECODE_TIER_LOW = "low"

        /**
         * 播放停滞判定阈值（见 [checkVideoStall]）：播放中超过这么久没有新帧渲染、
         * 或 currentPosition 一直不前进，即判定「画面冻住」。
         * 3s 足够长，不会把拖动/缓冲/切集的正常空窗算进来。
         */
        /**
         * 画面停滞时是否自动降一档画质。
         *
         * 默认 false：降档只是回避，不对症——用户要的是「卡完画面追回来」，不是「变糊」。
         * 现在一律先做原地 seek 重同步（把画面拉到音频时钟位置），同一集反复停滞才重建
         * 播放器（保持原档位）。需要旧行为时改 true 即可。
         */
        private const val STALL_AUTO_DOWNGRADE = false

        /**
         * 画面停滞判定阈值。
         *
         * 原来 3000ms：线上反馈「卡 1 秒多之后音画就不同步了」——低于阈值不触发自救，
         * 画面恢复后一直落后音频（ExoPlayer 不会主动追），只能切集才好。
         * 降到 1000ms：一次 1.2s 的冻屏就能被抓住，走「原地 seek 重同步」把画面拉回音频位置。
         * 静态画面不会误判：视频帧仍在按时间戳渲染，帧心跳照常（见 frameHeartbeat）。
         */
        // 用户反馈「停滞自救」比 2.1.6 更差（seek/重建引起跳帧与音画错位），
// 默认关闭自救动作，只保留诊断日志；要恢复把开关改 true（此时沿用 1s 阈值与不降档策略）。
private const val STALL_RESCUE_ENABLED = false

private const val VIDEO_STALL_MS = 1000L

        /** 两次停滞自救的最小间隔：避免 500ms 轮询在没救回来时连环触发。 */
        private const val STALL_RECOVER_GAP_MS = 15_000L

        /**
         * 「仅画面」停滞两次降档之间的最小间隔（ms）。
         *
         * 仅画面停滞的处置是降一档 + 重建（代价小），间隔太大会让 1080P 喂不上帧的
         * 弱解码器设备每 15s 才降一档，用户要卡着等好几轮；6s 足够覆盖一次重建+首帧。
         */
        private const val STALL_FRAME_GAP_MS = 6_000L

        /** 每集最多「弃缓存 + 重建播放器」的次数，超出就停止自救（源本身坏掉时防无限闪屏）。 */
        private const val STALL_MAX_REBUILDS = 2

        // ============ 「仅画面停滞」修复（fix/stall-render）新增开关与阈值 ============

        /**
         * 本次修复总开关：true = 走 [checkVideoStallFixed] + [escalateStall]；
         * false = 原样回到 [checkVideoStallLegacy]（1s 阈值 + 6s 间隔 + 受
         * [STALL_RESCUE_ENABLED] 约束的旧自救），用于线上出问题时一键回滚。
         */
        private const val HG_STALL_FIX = true

        /**
         * 「仅画面」停滞判定阈值（ms）。
         *
         * 旧值 1000ms 与真实解码行为不符：换档、首播升级（720P→1080P 切回高清）、seek 之后
         * 解码器重建本来就有 1~2s 空窗，1s 阈值必然误报。4s 仍远小于用户可感知的「卡死」（>8s），
         * 也不会漏掉真正的硬解楔死（applog2 故障态帧停是 6000ms 起步）。
         */
        private const val HG_STALL_FRAME_MS = 4_000L

        /** 「整体冻结」（进度也不走）判定阈值（ms）：缓冲/起播尾巴 1~2s 很常见，旧 1s 太急。 */
        private const val HG_STALL_HARD_MS = 2_500L

        /** 「仅画面」需要的连续确认次数（500ms 一次轮询）：两次 = 至少 1s 的稳定冻结。 */
        private const val HG_FRAME_CONFIRM_SAMPLES = 2

        /** 画面链路刚重建（首帧 / 画幅变化 / seek / 自救动作）后的判定宽限（ms）。 */
        private const val HG_WARMUP_MS = 3_000L

        /** 自救动作后的静默期（ms）：给新解码器出首帧的时间，期间不判停滞。 */
        private const val HG_QUIET_MS = 6_000L

        /** 整体冻结自救后的静默期（ms）：要重走取流+重建，给得更宽。 */
        private const val HG_HARD_QUIET_MS = 10_000L

        /** 真在缓冲（isLoading）时，进度冻结多少毫秒才当成死锁而不是慢网。 */
        private const val HG_BUFFER_GRACE_MS = 8_000L

        /** 递进式自救的总级数：重建解码器 → 降档 → 切软解 → 换 Surface，每级只做一次。 */
        private const val HG_LADDER_STEPS = 4

        /** 第 1 级「摘 Surface → 挂回」之间的间隔（ms），太短会被 Media3 合并成空操作。 */
        private const val HG_SURFACE_REATTACH_DELAY_MS = 120L

        /**
         * 切集后等待上一集解码器会话释放的最小间隔（ms，从切集起点起算）。
         * 线上对照：现场下载路径天然隔 4~5s 从不卡死，缓存命中秒切路径 7 次 4 卡——
         * 低配 ROM（ChangHong Android 5.1 / 983MB）旧 MediaCodec 会话没释放完就
         * 开新会话会楔死。缓存命中起播前补足到 600ms，现场路径（≥4s）不受影响。
         */
        private const val SWITCH_SETTLE_MS = 600L

        /** 陈旧临时文件（.part/.remux）的回收宽限期（ms）：比任何正常 remux 都长得多。 */
        private const val TEMP_FILE_GRACE_MS = 10 * 60_000L

        const val EXTRA_SERIES_ID = "series_id"
        const val EXTRA_TITLE = "title"
        const val EXTRA_COVER = "cover"

        // ===== 刷短剧（feed）模式 extras =====
        /** 剧单：series_id / 剧名 / 封面，三个列表按下标一一对应 */
        const val EXTRA_FEED_IDS = "feed_ids"
        /** 与 feed_ids 一一对应的标签（"|" 分隔），用于本地口味记忆 */
        const val EXTRA_FEED_TAGS = "feed_tags"
        const val EXTRA_FEED_TITLES = "feed_titles"
        const val EXTRA_FEED_COVERS = "feed_covers"
        /** 进入时从第几部开始（默认 0） */
        const val EXTRA_FEED_INDEX = "feed_index"
        /** 推荐流翻页游标：延续首页那次请求的 session/offset，避免重复取到同一页 */
        const val EXTRA_FEED_OFFSET = "feed_offset"
        const val EXTRA_FEED_SESSION = "feed_session"
        /** 起始位置下标（0-based），非集号 */
        const val EXTRA_EPISODE_POS = "episode_pos"
        const val EXTRA_VID_LIST = "vid_list"
        /** 与 vid_list 按下标一一对应的集号列表 */
        const val EXTRA_EP_LIST = "ep_list"

        /** 播放偏好存储（SettingsActivity 与播放页共用，s6 由播放页读取） */
        const val PREFS = "player_prefs"
        const val PREF_ASPECT = "aspect_mode"
        /** 手机播放页「翻转」：true = 横屏播放（横版画幅短剧） */
        const val PREF_LANDSCAPE = "player_landscape"
        const val PREF_QUALITY = "quality_mode"
        const val PREF_SPEED = "playback_speed"
        const val PREF_DANMAKU = "danmaku_enabled"
        /** 弹幕字号档位下标（0 小 / 1 中 / 2 大），播放页菜单可调 */
        const val PREF_DANMAKU_SCALE = "danmaku_scale"
        /** 弹幕区域档位下标（0 上部 / 1 中部 / 2 全屏），播放页菜单可调 */
        const val PREF_DANMAKU_AREA = "danmaku_area"
        const val PREF_DECODER_SOFT = "decoder_soft"
        /** 遥控快进/快退基础步长（ms），设置页可调，默认 15 秒 */
        const val PREF_SEEK_STEP = "seek_step"
        /** 播完一集是否自动进入下一集 */
        const val PREF_AUTO_NEXT = "auto_next"
        /** 弹幕前瞻预拉距离（ms）：提前把当前位置之后 90s 的弹幕沿 cursor 链拉好 */
        private const val DANMAKU_LOOKAHEAD_MS = 90_000L
        /** 单轮 cursor 链最多连续翻页数（防止超长集一次拉取过久） */
        private const val DANMAKU_MAX_PAGES_PER_ROUND = 10
        /** 服务端页游标缺失 end_offset_time 时的兜底步长 */
        private const val DANMAKU_PAGE_FALLBACK_MS = 60_000L
        /** 已拉取链尾落后当前播放位置超过该值（如 seek 未触发回调）时，从新位置重建游标链 */
        private const val DANMAKU_CHAIN_STALE_MS = 30_000L

        /** 弹幕字号倍率：小 / 中 / 大（基准字号见 DanmakuView.updateTextSize） */
        private val DANMAKU_SCALES = floatArrayOf(0.8f, 1f, 1.3f)

        /** 弹幕区域占画面高度：上部 35% / 中部 55% / 全屏 85% */
        private val DANMAKU_AREAS = floatArrayOf(0.35f, 0.55f, 0.85f)

        /** 弹幕失败重试：最多次数与退避间隔 */
        private const val DANMAKU_MAX_ATTEMPTS = 3
        private const val DANMAKU_RETRY_DELAY_MS = 5000L

        /** 快进退基础步长：15 秒 */
        private const val QUICK_SEEK_MS = 15_000L
        /** 长按叠加的最大重复级数（避免一次跨太多） */
        private const val MAX_SEEK_REPEAT = 7

        /** 判为"真的播完"的容差：位置需在片尾 1.5s 内 */
        private const val END_TOLERANCE_MS = 1500L
        /** 续播的最小进度：小于 5s 视为从头看 */
        private const val RESUME_MIN_MS = 5_000L
        /**
         * 续播的片尾余量：上次位置距片尾不足该值（或时长 10%，取小）时视为已看完，
         * 从头播。若只留几秒余量，用户续播进去还没看清就 STATE_ENDED 自动跳集，
         * 观感仍是"点进去就跳下一集"（用户反馈的恶性 bug 场景）。
         */
        private const val RESUME_TAIL_MARGIN_MS = 15_000L
        /** 播放中写观看历史的节流间隔 */
        private const val HISTORY_WRITE_INTERVAL_MS = 10_000L

        /** 双击返回退出的时间窗口：2 秒内连按两次返回键直接退出 */
        private const val EXIT_INTERVAL_MS = 2_000L

        /** 手机端上下滑切集：判定为纵向滑动的最小位移（dp） */
        private const val SWIPE_SLOP_DP = 24

        /** 手机端上下滑切集：真正触发切集的位移阈值（dp） */
        private const val SWIPE_TRIGGER_DP = 80

        /**
         * 切集抑制兜底时限：正常起播（含下载+解密）远快于此。
         * 到点仍未收到 STATE_READY/onPlayerError 就强制解除，保证上下键不锁死。
         */
        private const val SWITCH_GUARD_MS = 45_000L

        /**
         * 起播 loading 的延迟显示时长：本地缓存命中通常 200~400ms 就出首帧，
         * 立刻弹转圈会让「无感切集」闪一下，反而割裂。
         */
        private const val LOADING_SHOW_DELAY_MS = 400L

        /** 命中本地缓存的切集：给更长的转圈宽限，避免每次换集闪一下 loading */
        private const val LOADING_SHOW_DELAY_CACHED_MS = 1200L

        /**
         * 起播 loading 的兜底隐藏时长：个别 ROM 不回调 onRenderedFirstFrame，
         * 到点强制收起，避免转圈永远挂在画面上。
         */
        private const val FIRST_FRAME_HIDE_MS = 8_000L

        /** tkhd 解析时读取的文件头长度（moov 通常在前 256KB 内）。 */
        private const val MOOV_PROBE_BYTES = 256 * 1024

        /**
         * 预加载窗口：提前把当前集之后 N 集下载解密进缓存。
         *
         * BUG-127：原为 5，真机日志实证取流接口空 body 是服务端按<b>请求频率</b>的
         * 瞬时抖动（同域名同身份同一集，空 6~13 次后必成功）。窗口每大 1 集就多
         * 一次 video_model 取流 + 一次整集下载，5 集窗口把每集周期的取流请求压到
         * 6 次，正是用户反馈「每播 1-3 分钟就报 HG 接口未放行本机」的直接推手。
         * 砍到 1：保留「下一集秒开」这一最核心收益，取流频率降为原来的 1/3。
         * 手动跳集（选集弹窗）仍走现场取流+下载，只是没有预热缓存。
         */
        /**
         * 预取窗口深度：当前集之后预下载几集。
         * 2 = 下一集 + 下下一集：用户刷得快（一集几十秒）时，第 2 集也有机会赶在切过去前备好。
         */
        private const val PREFETCH_AHEAD = 2

        /**
         * 起播时若本集正在被预取，最多等它落盘的时间。
         * 单集下载 1~3s（线上实测 1.2~2.7s），超时说明预取卡在慢节点，
         * 此时取消它走现场下载，比继续干等更快。
         */
        private const val PREFETCH_ADOPT_WAIT_MS = 8_000L

        /**
         * 预取失败退避基线（实际按播放倍速折算壁钟：2.0x 时减半）。
         * 旧实现是永久拉黑，一次网络瞬断就让整部剧后续集数再无缓存。
         */
        private const val PREFETCH_FAIL_BACKOFF_MS = 60_000L

        /**
         * 发起预加载前要求的最小空闲堆（字节）。
         * 低于它说明当前集已把堆吃得差不多（软解高分辨率尤甚），此时再起
         * 下载+重封装极易 OOM（线上 1.3GB 盒子空闲堆仅 5MB 时申请 21MB）。
         */
        private const val PREFETCH_MIN_FREE_HEAP_BYTES = 48L * 1024 * 1024

        /**
         * 媒体 CDN 限流（HTTP 429）后的预加载冷却时长。
         * 线上日志显示限流窗口约 1~3 分钟：冷却期内一条预加载请求都不发，
         * 到期后清空失败标记重新预取，让窗口自然结束。
         */
        private const val PREFETCH_COOLDOWN_MS = 90_000L

        /**
         * 起播总时间预算（R-01，用户已拍板）。用户在屏幕前等起播，
         * 下载+退避的总耗时封顶：超时放弃剩余变体早报错，提示可点重试，
         * 而不是转圈几分钟。预加载是后台行为，不受此预算限制。
         */
        private const val STARTUP_MEDIA_BUDGET_MS = 30_000L

        /** 倍速档位 */
        val SPEEDS = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

        /**
         * 软解时的倍速上限。软解喂不上帧时 ExoPlayer 只能丢帧，
         * 表现为「声音正常、画面越来越慢」（用户报的音画不同步）。
         */
        const val SOFT_DECODE_MAX_SPEED = 1.5f

        /** 画幅模式：适应（默认，保持比例）/ 拉伸 / 原始 / 填充 */
        const val ASPECT_FIT = 0
        const val ASPECT_STRETCH = 1
        const val ASPECT_ORIGINAL = 2
        const val ASPECT_FILL = 3

        private enum class AspectMode(val labelRes: Int) {
            FIT(R.string.aspect_fit),
            STRETCH(R.string.aspect_stretch),
            ORIGINAL(R.string.aspect_original),
            FILL(R.string.aspect_fill)
        }

        private val ASPECT_MODES = AspectMode.values()

        /**
         * 清晰度档位。`capHeight` 为传给取流接口的像素高上限：
         *  - `-1` = 自动，按设备能力判定（低端设备 720，其余不限）
         *  - `0`  = 原画，不限制（取服务端最高档）
         * 其余为显式上限，服务端从变体列表里挑「不超过该值的最优档」；
         * 若该剧没有对应档位，会自动回退到最接近的档（不会无源可播）。
         */
        private enum class QualityMode(val labelRes: Int, val capHeight: Int) {
            AUTO(R.string.quality_auto, -1),
            P480(R.string.quality_480, 480),
            P720(R.string.quality_720, 720),
            P1080(R.string.quality_1080, 1080),
            ORIGIN(R.string.quality_origin, 0)
        }

        private val QUALITY_MODES = QualityMode.values()

        /** 「自动」档下标（默认档）。 */
        const val QUALITY_AUTO = 0
    }
}
