package com.houg.tv

import android.app.Application
import com.houg.tv.data.SearchHistory
import com.houg.tv.data.WatchHistory
import com.houg.tv.net.HevcVeto
import com.houg.tv.net.HttpClientProvider
import com.houg.tv.net.NetClient
import com.houg.tv.sign.DeviceRegister
import com.houg.tv.sign.HostPool
import com.houg.tv.sign.TncHostSource
import com.houg.tv.util.AppLog
import com.houg.tv.util.CrashLogger
import com.houg.tv.util.DeviceInfo
import java.io.File

/** 全局单例容器：提供网络层、观看历史/收藏、搜索历史的全局访问。 */
object App {
    lateinit var instance: Application
        private set
    lateinit var netClient: NetClient
        private set
    lateinit var watchHistory: WatchHistory
        private set
    lateinit var searchHistory: SearchHistory
        private set

    fun init(app: Application) {
        instance = app
        // 注入注册身份的上下文（读落盘 device_id/install_id），必须在 NetClient 之前
        DeviceRegister.attach(app)
        // 注入域名池上下文：坏域名记忆落盘，重启后不再撞已知坏节点
        HostPool.attach(app)
        // TNC 动态域名：拉服务端下发的 API 主机（失败静默，沿用内置域名池）
        TncHostSource.attach(app)
        TncHostSource.refreshIfStaleAsync()
        netClient = NetClient(HttpClientProvider.get())
        // 签名参数：先恢复本机上次自愈得到的值（冷启动不白扫），随后端配置覆盖
        com.houg.tv.sign.SignConfig.attach(app)
        com.houg.tv.sign.SignConfig.applyPersisted(app)
        // [测试版] 接口配置：assets 内建 -> 远端热更新（改配置不用重装 APK）
        com.houg.tv.net.EndpointConfig.load(app)
        com.houg.tv.sign.SignerChain.attach(app)
        // 远端配置刷新推迟 2s：冷启动前 1~7s 内它在后台并发 2 个 HTTPS（各 8s 超时），
        // 与首屏 catalog 抢 DNS/TLS 建连。配置落后时下次启动会补刷，不会漏更新。
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            com.houg.tv.net.EndpointConfig.refreshRemoteAsync(app)
        }, 2000L)
        // 注入季缓存落盘目录：同系列剧集 24h 缓存，冷启动也能复用（剧集更新极慢）
        netClient.setCacheDir(File(app.filesDir, "netcache"))
        watchHistory = WatchHistory(app)
        searchHistory = SearchHistory(app)
        // 开启日志文件持久化（全量、跨启动保留），必须在第一笔日志之前
        AppLog.attach(app)
        // [exp/abi-consistency] 32 位取流 ABI 四变体实验开关：启动即读
        // /sdcard/Android/data/com.houg.tv/files/exp.flag（0..3，缺省 0），进程内只读一次
        com.houg.tv.net.AbiExp.warm(app)
        // 取流归因：进程启动打一条环境行（HgEnv），云端拿到 applog 即可确认版本/ABI/机型。
        // 开关在 NetClient.HG_REQ_SUMMARY，关掉返回 null 即不写。
        NetClient.hgEnvLine()?.let { AppLog.d("HgEnv", it) }
        // HEVC 解码否决持久化：扫上一次启动的日志判断是不是解码器把进程拖死的，
        // 并载入已落盘的否决标记（冷启动后取流仍只挑 H.264）。必须在 AppLog.attach 之后。
        HevcVeto.attach(app)
        // 全局崩溃捕获：之前用户反馈"点进去闪退回选集界面"却无迹可查，
        // 装上它之后任何未被捕获的异常都会落到日志文件，便于远程定位。
        CrashLogger.install(app)
        // ANR 类「闪退」取证：进程被系统 ANR 杀掉时不会有任何异常记录，用户只会说
        // 「闪退」。看门狗在主线程停滞 8s 时把主线程栈写进日志文件，用户一次上传即可定位。
        com.houg.tv.util.MainThreadWatchdog.watch()
        // 启动即记录设备配置信息，日志页可直接查看
        AppLog.d("DeviceInfo", "启动完成。\n" + DeviceInfo.describe(app))
        // 启动即异步补注册（已注册过则直接用落盘身份）。搜索必须用注册过的
        // device_id+install_id，播放前 NetClient 还会同步兜一次。
        // 身份落盘后立刻通知 metasec 重绑，避免后台预热线程抢先绑了官方兜底 did；
        // 若预热已完成，则走 post-init setter 热切换（不重跑 MSManagerUtils.init）。
        Thread {
            try {
                val r = DeviceRegister.ensureRegistered(HttpClientProvider.get())
                // 无论是否本次新注册，身份落盘后都确认 metasec 已按当前身份就绪：
                // 后台预热线程可能先于注册完成而绑了官方兜底 did，或 init 早于 blob 铺好。
                com.houg.tv.sign.metasec.MetasecSettingsInstaller.install(app)
                // init 改到 :signer 独立进程里做（MetasecIso）：主进程不再碰 metasec 的 native，
                // 32 位机型在这段 native 里必崩，崩了也不能带走主界面。
                com.houg.tv.sign.metasec.MetasecIso.warmup(app)
                if (r != null) {
                    // 身份池预热：新注册身份必空（2026-12-04 服务端策略），
                    // 必须提前补注册备用身份让它「养熟」，取流全空时才有老身份可切。
                    netClient.warmIdentityPool()
                }
            } catch (t: Throwable) {
                // 失败已记入 AppLog；下次启动或下次播放再试
            }
        }.start()
    }
}

class TvApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // :signer 子进程只跑 metasec 签名（SignerService），不要在这里重复整套 App 初始化：
        // 否则子进程也会建 NetClient、跑注册、开看门狗，既浪费又可能把主进程状态搅乱。
        if (isSignerProcess()) {
            // 但日志必须落盘：原先这里直接 return，AppLog.attach 从未执行，子进程里的
            // MetasecSigner.log() 只写 android.util.Log（线上抓不到 logcat），于是
            // 2.1.6.4(220) 真机日志里一行 metasec 初始化都没有，崩在哪一步完全无痕。
            // attachSecondary 只做单行 O_APPEND 追加：不建内存缓冲、不轮转、不 rename。
            AppLog.attachSecondary(this)
            AppLog.signer("HgSigner attach proc=:signer pid=" + android.os.Process.myPid()
                    + " bits=" + AppLog.abiBits())
            return
        }
        App.init(this)
        // 升级自愈：签名停用哨兵带版本戳，当前 versionCode 高于上次运行版本号时清掉哨兵。
        // 线上 2.1.6.4 的存量用户 prefs 里已落了 sign_disabled=true（无版本戳），
        // 不清就永远 supported=false → builtin 链(Medusa 652B) → 网关 200 空体。
        com.houg.tv.sign.metasec.MetasecSigner.onUpgradeCheck(this)
        // 崩溃哨兵自检：上个进程若死在 metasec 的 native 签名段，第 1 次只做本会话规避
        // （不动落盘标记），第 2 次才带版本戳落盘停用 —— 之后取流走自研签名链，
        // 线上 32 位机型（MI PAD/q201）取流即闪退只能这样止血。
        com.houg.tv.sign.metasec.MetasecSigner.recoverFromCrash(this)
        // 把哨兵状态压成一行 HgSignSentinel state=… 写进 applog：现场只有用户上传的
        // applog（logcat 拿不到），要能一眼看出这台机器是「落盘停用 / 本会话否决 /
        // 原生崩溃计数到阈值 / init 超时」中的哪一种，否则只能靠猜。
        com.houg.tv.sign.metasec.MetasecSigner.logStartupState()
        // [metasec] 官方签名器预热：init 在 :signer 子进程里做（主进程不碰 native，崩了无感）。
        // AP 列表采集由 native 定时器在 init 后约 17.5s 触发，越早 init 首播等待越短。
        Thread {
            try {
                com.houg.tv.sign.metasec.MetasecSettingsInstaller.install(this)
            } catch (t: Throwable) {
                android.util.Log.w("MetasecPort", "settings install fail", t)
            }
            if (!com.houg.tv.sign.metasec.MetasecSigner.signDisabled()) {
                com.houg.tv.sign.metasec.MetasecIso.warmup(this)
            }
        }.start()
    }

    private fun isSignerProcess(): Boolean {
        return try {
            val pid = android.os.Process.myPid()
            val cmdline = File("/proc/$pid/cmdline").readText().trim('\u0000', ' ', '\n')
            cmdline.endsWith(":signer")
        } catch (t: Throwable) {
            false
        }
    }
}
