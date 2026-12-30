package com.houg.tv.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import com.houg.tv.net.HttpClientProvider
import com.houg.tv.util.AppLog
import okhttp3.Request
import org.json.JSONObject
import java.io.File

/**
 * 热更新：检查 + 下载 + 唤起安装。
 *
 * 架构（2026-10 迁移后）：本地代码 → Git 仓库 → EdgeOne Pages 自动部署 → 电视直接读托管域名。
 * 电视端只接触托管域名，不直连 GitHub（raw.githubusercontent.com 国内不可达）。
 * 原 Cloudflare Worker 链路因账号被封已作废（详见 HOTUPDATE-PLAN.md）。
 *
 * 清单 update.json（v2，向后兼容旧字段）：
 * ```json
 * {
 *   "versionCode": 118,
 *   "versionName": "1.0.18",
 *   "apk": "h\u006fnggu\u006f-1.0.18.apk",
 *   "notes": "修复xxx",
 *   "sha256": "（非空则强校验）",
 *   "apk64": "h\u006fnggu\u006f-1.0.18-arm64.apk",
 *   "sha256_64": "64 位包的 SHA-256（非空则强校验）",
 *   "mirrors": ["https://其它源/update.json"],
 *   "logApi": "https://托管域名/api/log"
 * }
 * ```
 *
 * 双包分发：每次发版同时产出 32 位（armeabi-v7a）与 64 位（arm64-v8a）两个 APK。
 * 客户端按**当前进程位数**（[android.os.Process.is64Bit]，API 21+）选包——32 位包
 * 装在 64 位设备上进程也是 32 位，会继续拿 32 位包（保证可安装）；64 位包进程为
 * 64 位，拿 64 位包。清单缺 apk64 时回落 apk，旧清单照常工作。
 *
 * **清单自举**：成功读到任何一份清单后，把原文落盘；下次检查的源列表 = 硬编码源
 * ∪ 清单里的 mirrors ∪ 上次命中的源。以后换托管只改清单，不必再发 APK。
 */
object UpdateChecker {

    /**
     * 旧托管域名（KataBump 免费二级域名，NS 曾指向 Cloudflare）。
     *
     * 2026-10 CF 账号被封后 Worker 已消失（GET /update.json 返回 403），但 DNS 解析仍正常。
     * 保留在源列表里有两个作用：
     * 1) 若把该域名的 NS 改指新托管（EdgeOne），已装客户端无需重装即可恢复更新；
     * 2) 作为备用源：403 是快速失败，不拖慢整体检查。
     */
    const val HOST = "https://h\u006fnggu\u006f.kdns.fr"

    /**
     * 新主源（EdgeOne Pages 自定义域名）。
     *
     * 为什么是 `www.` 子域名而不是根域 `h\u006fnggu\u006f.kdns.fr`：
     * EdgeOne 只提供 CNAME 接入，而 KataBump 明确禁止在 zone apex（@）放 CNAME
     * （与 SOA/NS 冲突，RFC 1034），所以根域无法指向 EdgeOne，只能用子域名。
     *
     * 注意：**不带结尾斜杠**；EdgeOne 项目默认域名（*.edgeone.site / *.pages 系列）
     * 在国内不可匿名访问（合规限制），必须走这个已备案豁免的自定义域名 + 免费证书。
     * 填好后即具备「清单自举」能力：以后换托管只改 update.json 的 mirrors，不用再发 APK。
     */
    const val NEW_HOST = "https://www.h\u006fnggu\u006f.kdns.fr"

    /**
     * 硬编码源列表。**语义已变更（2026-12，P0-2）：全部探测后取 versionCode 最大者**，
     * 不再是「首个 2xx 即采用」——旧语义下 Gitee 的陈旧清单会直接终结整条链（见 [check]）。
     *
     * 实际使用的源 = 本列表 ∪ 上次成功清单里的 mirrors ∪ 上次命中的源（见 [sources]）。
     * 即使将来硬编码源全部失效，只要本地还存着一份旧清单，就能从 mirrors 自举到新源。
     *
     * 历史教训：`*.workers.dev` 在国内遭**系统性 DNS 污染**（被投毒到 Facebook / Dropbox
     * 的 IP 段），任何国内网络都连不通，永远不要再加回源列表。
     *
     * 顺序（2026-12 调整）：`www.` 子域 → jsDelivr → Gitee → 旧裸域。
     *  - `www.` 子域优先：解析实测稳定，部分电视（如 VIDAA）上裸域 `h\u006fnggu\u006f.kdns.fr`
     *    会 DNS 解析失败，若排前面会白等一轮超时才切到可用域；
     *  - **Gitee 降为 jsDelivr 之后**：Gitee 仓库里的 update.json 曾长期停在 217 / 2.1.6.1
     *    （审计 upgrade-chain-audit.md §P0-2 实测），它只配做兜底，不该比官方源/jsDelivr 先被采信；
     *  - 顺序只决定「同版本时选谁」与预算分配，版本号仍是第一优先级（见 [check]）。
     */
    /**
     * Gitee 镜像（国内直连，实测 8.5MB/6.2s ≈ 1.4MB/s，比 EdgeOne 快百倍级）。
     * 仓库只放发布物：update.json + 双 ABI APK + endpoints.json。
     *
     * ⚠️ Gitee raw 对 **>10MB 的单文件返回 403**（`large file require login for access.`）：
     * 32 位包 9MB 能下，arm64 包 12.8MB 一律 403。所以它只能当 32 位包的首选，
     * arm64 必须靠下面的 jsDelivr/GitHub 或 EdgeOne（见 [download] 的候选排序）。
     *
     * ⚠️ 清单新鲜度不可信：仓库的 update.json 曾长期停在 217 / 2.1.6.1（发版脚本默认
     * 不同步 Gitee，要 `-SyncGitee` 才同步），因此它排在 jsDelivr 之后，且**不再**能
     * 凭「首个 2xx」把整条检查链锁死（见 [check]）。
     */
    const val GITEE_MIRROR = "https://gitee.com/cheng-xue-official/gengxin/raw/master"

    /**
     * jsDelivr 的 GitHub 加速（发布仓 hongguoA 的 public/ 目录）。
     * 实测 arm64 12.8MB 全量 200、速度优于 EdgeOne，且不受 Gitee 的 10MB 限制。
     */
    const val JSDELIVR_MIRROR =
        "https://cdn.jsdelivr.net/gh/chengxue-official/hongguoA@main/public"

    /** GitHub 原始地址（国外线路，国内常被墙，仅作最后一档）。 */
    const val GITHUB_MIRROR =
        "https://raw.githubusercontent.com/chengxue-official/hongguoA/main/public"

    /**
     * 源列表（P0-2 修复后的顺序）：官方主源 → jsDelivr → Gitee → 旧裸域。
     * Gitee 退到 jsDelivr 之后——它的清单可能就是 217，排前面只会喂给客户端过期版本。
     */
    private val HOSTS = listOf(NEW_HOST, JSDELIVR_MIRROR, GITEE_MIRROR, HOST)

    /** 清单与自举源的持久化（成功读到清单后落盘，供下次检查与日志地址使用）。 */
    private const val PREFS = "update_checker"
    private const val PREF_MANIFEST = "manifest"
    private const val PREF_LAST_HOST = "last_good_host"

    /** 每个域名的尝试次数：Cloudflare 边缘偶发 TCP/握手被重置，重试一次即可恢复。 */
    /** 下载专用 OkHttp：APK 十几 MB，慢速网络下单次读可能停顿很久，必须给长超时 */
    private val downloadClient: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(0, java.util.concurrent.TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private const val ATTEMPTS_PER_HOST = 3

    /** 重试前的等待，避免连续撞上同一段网络抖动。 */
    private const val RETRY_DELAY_MS = 400L

    /**
     * 整次检查更新的总耗时上限（毫秒）。到点立刻用「已经拿到的最大 versionCode」收工。
     *
     * 为什么需要：改为「全部源都探一遍」后，最坏情况是 4 个源各自吃满 connectTimeout(8s)
     * ≈ 32s，比旧实现的「首个成功即返回」还慢。8s 后必须给用户/启动流程一个确定答案。
     * 单次请求的超时值（HttpClientProvider: connect 8s / read 20s；下载 client 60s）
     * **一律不动**，这里只是在外层加一个总预算。
     */
    private const val CHECK_BUDGET_MS = 8_000L

    /** 单个源在预算内至少分到的时间片：低于它就不值得再发请求（直接判为预算耗尽）。 */
    private const val MIN_PER_SOURCE_MS = 1_200L

    private const val TAG = "UpdateChecker"

    /**
     * 源选择状态行的日志 tag。需求要求「一行 AppLog 记录各源状态（url/http/vc/耗时）」，
     * 独立成 "Update" 便于 `logcat -s Update` 直接过滤，不打散原有 "UpdateChecker" 日志族。
     */
    private const val TAG_SOURCE = "Update"

    /** 拉起安装器前的最小合法 APK 体积：小于此值基本可判定为空包/写盘截断的坏包。 */
    private const val MIN_APK_BYTES = 64 * 1024L

    private fun updateUrl(host: String): String {
        val h = host.trimEnd('/')
        // 源可能是完整清单 URL（mirrors 里的 xxx/update.json），此时原样使用
        return if (h.endsWith(".json")) h else h + "/update.json"
    }

    /** 远端版本信息。 */
    data class Remote(
        val versionCode: Int,
        val versionName: String,
        val apkUrl: String,
        val notes: String,
        /** APK 的 SHA-256（十六进制）。空 = 老清单，只做长度校验。 */
        val sha256: String = "",
        /** 清单镜像（完整 update.json URL），下次检查时并入源列表（自举）。 */
        val mirrors: List<String> = emptyList(),
        /** 日志上传地址（随清单热切换）。空 = 调用方沿用内置默认。 */
        val logApi: String = "",
        /**
         * 64 位进程被迫回落 32 位包的原因（清单缺 apk64 / 缺 sha256_64）；空 = 未回落。
         *
         * 交给 [install]：本机若是 64 位专属（SUPPORTED_ABIS 里没有 armeabi-v7a），装
         * 32 位包必报 `INSTALL_FAILED_NO_MATCHING_ABIS`，用户只看到「应用未安装」（审计 P1-2）。
         */
        val abiFallbackReason: String = ""
    )

    /** 检查结果：hasUpdate=有新版本；message=给用户的提示。 */
    data class CheckResult(val hasUpdate: Boolean, val remote: Remote?, val message: String)

    /**
     * 单次源探测的结果（只用于日志与选源，不对外）。
     *
     * 为什么要留这个结构：旧实现「首个 2xx 即 return」，出错时只知道最后一个域名的超时，
     * 各源到底回了几几年几月的清单、谁快谁慢，日志里一概没有——P0-2 就是这么潜伏下来的。
     */
    private data class Probe(
        val host: String,
        /** HTTP 状态码；0 = 没拿到响应（DNS/连接/超时）。 */
        val http: Int = 0,
        val versionCode: Int = -1,
        val note: String = "",
        val elapsedMs: Long = 0,
        val text: String = "",
        val remote: Remote? = null
    ) {
        /** 状态行里每源一段：url、http、vc、耗时（需求要求的四要素）。 */
        fun describe(): String {
            val vc = remote?.versionCode?.toString() ?: "-"
            return "url=" + updateUrl(host) +
                    " http=" + (if (http == 0) "n/a" else http.toString()) +
                    " vc=" + vc +
                    " 耗时=" + elapsedMs + "ms" +
                    (if (note.isEmpty()) "" else " 备注=" + note)
        }
    }

    /**
     * 同步检查更新（网络操作，调用方需切 IO 线程）。
     *
     * **源选择策略（2026-12 重写，P0-2）**：旧实现按 [sources] 顺序逐个试，**首个 2xx 即
     * 采用并 return**。Gitee 镜像的清单停在 217 / 2.1.6.1 时，主源一挂客户端就会拿 217 与
     * 本机的 220 比大小 → 判「已是最新」→ 后面可能已经更新的 jsDelivr 再不尝试，用户被钉死。
     * 现在的规则：
     *  1. 逐源探测（[ATTEMPTS_PER_HOST] 次只用于网络异常，非 2xx / 清单坏立刻换源），
     *     **收集**所有 2xx 清单，不做短路 return；
     *  2. 取 versionCode **最大**的那份为准；同 versionCode 时 HTTPS 优先 → 官方源优先 →
     *     源序靠前者优先；
     *  3. 整次检查有总预算 [CHECK_BUDGET_MS]，每个源的切片按「剩余预算 / 剩余源数」现算，
     *     一个慢源吃不掉后面镜像的机会，到点即用已拿到的最大者；
     *  4. 落盘的清单也换成选中的那份（mirrors / logApi 自举随之取最新）。
     *
     * 另：无论成功失败都会打**一行** `Update` tag 的状态日志（各源 url/http/vc/耗时），
     * 只在「选中的清单不比本机新却另有更高版本源」（防御告警）与「所有源都失败」时
     * 才会额外被 QA 关注；**不弹任何额外 UI**。
     *
     * ⚠️ 错误信息必须**聚合**各次尝试的真实原因，绝不能只留最后一条——
     * 旧版 lastErr 被后一个域名覆盖，报错永远显示兜底域名的超时，
     * 用户看到「连不上 workers.dev」实则主域名早已失败，排查方向被带偏。
     * @param context 仅用于持久化清单（读取自举源），可传 Application Context
     * @param currentVersionCode 本机安装的 versionCode
     */
    fun check(context: Context, currentVersionCode: Int): CheckResult {
        val startAt = System.currentTimeMillis()
        val deadline = startAt + CHECK_BUDGET_MS
        val hosts = sources(context).filter { it.isNotBlank() && it.startsWith("http") }
        val probes = ArrayList<Probe>(hosts.size)
        val errors = ArrayList<String>()

        for (idx in hosts.indices) {
            val host = hosts[idx]
            val remaining = deadline - System.currentTimeMillis()
            if (remaining < MIN_PER_SOURCE_MS / 2) {
                // 预算见底：剩下的源直接记「未尝试」，别让整次检查无限拖长
                for (j in idx until hosts.size) probes.add(Probe(hosts[j], note = "总预算耗尽，未尝试"))
                break
            }
            // 时间片：剩余预算平摊给「本轮及之后」的源。主源整段 TCP 超时（8s）时，
            // 后面三个镜像仍然各有一次机会——旧实现里这种超时会把整条链一起吞掉。
            val sliceMs = maxOf(MIN_PER_SOURCE_MS, remaining / (hosts.size - idx))
            val sliceEnd = System.currentTimeMillis() + minOf(sliceMs, remaining)
            probes.add(probeHost(host, sliceEnd, deadline, errors))
        }

        val ok = probes.filter { it.remote != null }
        // 排序：versionCode 降序 → HTTPS 优先 → 官方源优先 → 源序靠前（同版本时）
        val best = ok.sortedWith(
            compareByDescending<Probe> { it.remote!!.versionCode }
                .thenByDescending { if (it.host.startsWith("https", ignoreCase = true)) 1 else 0 }
                .thenByDescending { if (isOfficialHost(it.host)) 1 else 0 }
                .thenBy { p -> hosts.indexOf(p.host).let { if (it < 0) Int.MAX_VALUE else it } }
        ).firstOrNull()

        if (best == null) {
            // 全部源失败：一行状态（url/http/vc/耗时）+ 聚合原因，保留「不许只留最后一条」的教训
            AppLog.d(TAG_SOURCE, statusOf(probes, null, currentVersionCode, "全部源失败"))
            val msg = "检查失败：" + (if (errors.isEmpty()) "无可用源" else errors.joinToString("；"))
            AppLog.d(TAG, msg)
            return CheckResult(false, null, msg)
        }

        val remote = best.remote!!
        // 落盘「选中的那份」清单：mirrors 自举 / logApi 热切换都应取最新，而不是首个 2xx 的旧清单
        if (best.text.isNotEmpty()) rememberManifest(context, best.text, best.host)
        AppLog.d(
            TAG, "检查更新成功 选中=" + best.host + " 远端=" + remote.versionName +
                    "(" + remote.versionCode + ") 总耗时=" + (System.currentTimeMillis() - startAt) + "ms"
        )

        // 防御告警：选中的清单不比本机新，却存在另一源 2xx 且 versionCode 更大。
        // 取最大者之后理论上不可能同时成立；真出现说明选源逻辑有 bug（或清单在探测途中被换），
        // 必须把各源状态留进日志，否则又只能靠猜。
        val newerElsewhere = ok.any { it !== best && it.remote!!.versionCode > remote.versionCode }
        val anomaly = remote.versionCode <= currentVersionCode && newerElsewhere
        AppLog.d(
            TAG_SOURCE,
            statusOf(
                probes, best, currentVersionCode,
                if (anomaly) "防御告警：选中清单不比本机新，但另有源版本更高，检查选源逻辑" else "OK"
            )
        )
        return if (remote.versionCode > currentVersionCode) {
            CheckResult(true, remote, "发现新版本 v" + remote.versionName)
        } else {
            CheckResult(false, remote, "已是最新版本 v" + remote.versionName)
        }
    }

    /** 一行汇总：本机 vc、选中源、每个源的四要素状态。 */
    private fun statusOf(probes: List<Probe>, selected: Probe?, current: Int, head: String): String {
        val sb = StringBuilder()
        sb.append('[').append(head).append("] 本机vc=").append(current)
        sb.append(" 选中=").append(
            if (selected == null) "无"
            else selected.host + "(vc=" + (selected.remote?.versionCode ?: -1) + ")"
        )
        for (p in probes) sb.append(" || ").append(p.describe())
        return sb.toString()
    }

    /** 内置官方源（EdgeOne 自定义域）：同版本时优先采信它，而不是第三方镜像。 */
    private fun isOfficialHost(host: String): Boolean {
        val h = host.trimEnd('/')
        return h.equals(NEW_HOST.trimEnd('/'), ignoreCase = true) ||
                h.equals(HOST.trimEnd('/'), ignoreCase = true)
    }

    /**
     * 探测单个源：在 [sliceEnd] / [hardDeadline] 之间把 OkHttp 的 **整次调用超时**收紧到
     * 剩余预算（不改全局 client 的超时值），返回探测结果。
     *
     * 重试（[ATTEMPTS_PER_HOST]）只给网络异常；HTTP 非 2xx 与清单格式错误直接换源——
     * 同一个 URL 再试三次也不会把 404 变成 200。
     */
    private fun probeHost(
        host: String,
        sliceEnd: Long,
        hardDeadline: Long,
        errors: MutableList<String>
    ): Probe {
        val begin = System.currentTimeMillis()
        var lastHttp = 0
        var lastNote = ""
        for (attempt in 1..ATTEMPTS_PER_HOST) {
            val now = System.currentTimeMillis()
            val leftInSlice = sliceEnd - now
            val leftTotal = hardDeadline - now
            if (leftInSlice <= 0 || leftTotal <= 0) {
                lastNote = if (lastNote.isEmpty()) "超时（预算内未取到清单）" else lastNote
                break
            }
            val callMs = minOf(leftInSlice, leftTotal)
            try {
                val req = Request.Builder().url(updateUrl(host))
                    .header("Cache-Control", "no-cache") // 确保拿到最新 update.json 而非缓存
                    .build()
                val call = HttpClientProvider.get().newCall(req)
                // 整次调用（解析+连接+TLS+读完 body）都卡在预算内；OkHttp 3.12 支持
                // Call.timeout()，个别 ROM 裁掉时忽略即可，外层还有硬截止时间兜着。
                try {
                    call.timeout().timeout(callMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (_: Throwable) {
                }
                val resp = call.execute()
                try {
                    lastHttp = resp.code()
                    val elapsed = System.currentTimeMillis() - begin
                    if (!resp.isSuccessful) {
                        errors.add("$host HTTP ${resp.code()}")
                        // 非 2xx 是确定性结果，换源，不重试同一地址
                        return Probe(host, lastHttp, -1, "HTTP ${resp.code()}", elapsed)
                    }
                    val text = resp.body()?.string() ?: ""
                    val remote = parse(text, host)
                    if (remote == null) {
                        // 单个源清单坏掉不能终止整条自举链：主源被投毒/截断时
                        // 后面的镜像才是救命的那一个。记录原因后换下一个源。
                        errors.add("$host 清单格式错误")
                        AppLog.d(TAG, "清单格式错误 host=$host，改试下一个源")
                        return Probe(host, lastHttp, -1, "清单格式错误", elapsed)
                    }
                    return Probe(
                        host = host, http = lastHttp, versionCode = remote.versionCode,
                        note = "第${attempt}次", elapsedMs = elapsed, text = text, remote = remote
                    )
                } finally {
                    resp.close()
                }
            } catch (e: Exception) {
                // 网络被重置/SSL 中断/DNS 失败/调用超时：聚合真实原因后重试
                val why = e.message ?: e.javaClass.simpleName
                errors.add("$host 第${attempt}次 $why")
                AppLog.d(TAG, "检查更新失败 host=$host 第${attempt}次: $why")
                lastNote = why
                if (attempt < ATTEMPTS_PER_HOST) {
                    // 退避也要留在时间片里，别把预算睡光
                    val backoff = minOf(RETRY_DELAY_MS, maxOf(0L, sliceEnd - System.currentTimeMillis()))
                    if (backoff > 0) {
                        try {
                            Thread.sleep(backoff)
                        } catch (_: InterruptedException) {
                        }
                    }
                }
            }
        }
        return Probe(
            host, lastHttp, -1,
            if (lastNote.isEmpty()) "失败" else lastNote,
            System.currentTimeMillis() - begin
        )
    }

    private fun parse(text: String, host: String): Remote? = try {
        val o = JSONObject(text)
        // 64 位进程优先拿 64 位包。BUG-119：清单没给 sha256_64 时不取 64 位包——
        // 无 sha256 等于裸下载，CDN/镜像被换成任意 APK 也校验不出来；32 位包在
        // 64 位设备上照样能装，宁可回落带校验的 apk/sha256。
        val proc64 = is64BitProcess()
        val apk64Field = o.optString("apk64", "")
        val sha64 = o.optString("sha256_64", "").trim()
        val use64 = proc64 && apk64Field.isNotEmpty() && sha64.isNotEmpty()
        val apk = o.optString(if (use64) "apk64" else "apk", "")
        if (apk.isEmpty()) null
        else Remote(
            versionCode = o.optInt("versionCode", 0),
            versionName = o.optString("versionName", "?"),
            // apk 用"命中成功的那个 host"拼绝对地址，避免主域名取到清单却从备用域名下载
            apkUrl = if (apk.startsWith("http")) apk else host.trimEnd('/') + "/" + apk.trimStart('/'),
            notes = o.optString("notes", ""),
            sha256 = if (use64) sha64 else o.optString("sha256", "").trim(),
            mirrors = parseMirrors(o.optJSONArray("mirrors")),
            logApi = o.optString("logApi", "").trim(),
            // 记录「64 位进程被迫装 32 位包」的原因，install() 才能提前识别
            // 64 位专属设备上必失败的安装（P1-2）
            abiFallbackReason = when {
                !proc64 || use64 -> ""
                apk64Field.isEmpty() -> "清单缺 apk64，回落 32 位包"
                else -> "清单缺 sha256_64，回落 32 位包"
            }
        )
    } catch (e: Exception) {
        null
    }

    /** 当前进程是否 64 位；个别 ROM 裁掉该方法时按 32 位处理（回落 apk 字段）。 */
    private fun is64BitProcess(): Boolean = try {
        android.os.Process.is64Bit()
    } catch (_: Throwable) {
        false
    }

    /** 读 mirrors 数组：只收 http(s) 绝对地址，去重并限 8 条，防脏清单把检查拖成龟速。 */
    private fun parseMirrors(arr: org.json.JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val u = arr.optString(i, "").trim()
            if (u.startsWith("http") && !out.contains(u)) out.add(u)
            if (out.size >= 8) break
        }
        return out
    }

    /* ==================== 清单持久化与源自举 ==================== */

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 记住最近一次读到的清单与命中源（mirrors 自举、logApi 热切换都依赖它）。 */
    private fun rememberManifest(context: Context, text: String, host: String) {
        try {
            prefs(context).edit()
                .putString(PREF_MANIFEST, text)
                .putString(PREF_LAST_HOST, host.trim())
                .apply()
        } catch (_: Exception) {
        }
    }

    private fun savedManifest(context: Context): JSONObject? = try {
        val s = prefs(context).getString(PREF_MANIFEST, null)
        if (s.isNullOrBlank()) null else JSONObject(s)
    } catch (_: Exception) {
        null
    }

    /** 清单下发的日志上传地址；空 = 未配置，调用方回退内置默认 [com.houg.tv.util.LogUploader.LOG_API]。 */
    fun savedLogApi(context: Context): String =
        savedManifest(context)?.optString("logApi", "")?.trim().orEmpty()

    /**
     * 本次检查的源列表（去重、保序）：
     * 硬编码 HOSTS → 上次清单里的 mirrors → 上次命中的源。
     */
    private fun sources(context: Context): List<String> {
        val out = LinkedHashSet<String>()
        for (h in HOSTS) {
            val v = h.trim()
            if (v.startsWith("http")) out.add(v.trimEnd('/'))
        }
        val saved = savedManifest(context)
        if (saved != null) {
            for (m in parseMirrors(saved.optJSONArray("mirrors"))) out.add(m.trimEnd('/'))
        }
        val last = try {
            prefs(context).getString(PREF_LAST_HOST, "").orEmpty()
        } catch (_: Exception) {
            ""
        }.trim()
        if (last.startsWith("http")) out.add(last.trimEnd('/'))
        return out.toList()
    }

    /** 从源地址取 scheme://host[:port]，用于拼同名 APK 的下载候选。 */
    private fun originOf(url: String): String = try {
        val u = java.net.URI(url)
        val port = if (u.port > 0) ":${u.port}" else ""
        val origin = "${u.scheme}://${u.host}$port"
        if (origin.length > "${u.scheme}://".length + 2) origin else url.trimEnd('/')
    } catch (_: Exception) {
        url.trimEnd('/')
    }

    /** 流式计算文件 SHA-256 并与清单比对（忽略大小写）。 */
    private fun sha256Matches(file: File, expected: String): Boolean {
        return try {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            val hex = md.digest().joinToString("") { String.format(java.util.Locale.US, "%02x", it) }
            hex.equals(expected.trim(), ignoreCase = true)
        } catch (e: Exception) {
            AppLog.d(TAG, "sha256 计算失败: ${e.message}")
            false
        }
    }

    /**
     * 同步下载 APK 到应用缓存目录（网络操作，调用方需切 IO 线程）。
     * 候选地址 = 清单命中的 URL + 各源（含 mirrors 自举源）拼出的同名文件，逐个尝试，
     * 抗"检查通了但下载域名被 reset"的情况。清单带 sha256 时逐个校验，损坏即换源。
     * @return 下载好的文件；失败返回 null 并写 [error]。
     */
    fun download(context: Context, remote: Remote, error: StringBuilder): File? {
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        // 先写临时文件，完成后改名，避免中断留下半截文件被误装
        val tmp = File(dir, "update.apk.part")
        val target = File(dir, "h\u006fnggu\u006f-${remote.versionName}.apk")
        val name = remote.apkUrl.substringAfterLast('/')
        // 下载候选顺序（2026-12 调整，P0-2 同批）：
        //   ① 清单命中源（官方/主源）——同源取包最不容易被换包，也最可能是最新那份；
        //   ② 清单里的 mirrors（**按数组顺序**，自举源优先于我们内置的镜像）；
        //   ③ jsDelivr（双 ABI 都能全量取到，速度好，但从第一降到官方源之后：
        //      它一旦抽风就是 3×(连接+读) 的等待，旧顺序最坏能把用户干等几分钟）；
        //   ④ Gitee（国内最快，但对 >10MB 单文件恒 403，arm64 秒失败不重试）；
        //   ⑤ GitHub raw（国内常被墙，兜底）；
        //   ⑥ sources() 派生的域名（内置域名 + 上次命中源，抗"清单变了但旧源还能用"）。
        val candidates = LinkedHashSet<String>().apply {
            add(remote.apkUrl)
            for (m in remote.mirrors) add(originOf(m).trimEnd('/') + "/" + name)
            add(JSDELIVR_MIRROR.trimEnd('/') + "/" + name)
            add(GITEE_MIRROR.trimEnd('/') + "/" + name)
            add(GITHUB_MIRROR.trimEnd('/') + "/" + name)
            for (h in sources(context)) add(originOf(h).trimEnd('/') + "/" + name)
        }
        // 每个候选地址试 ATTEMPTS_PER_HOST 次（APK 十几 MB，边缘抖动一次就会断流），
        // 各地址的真实原因**累积**写入 error，不要每轮清空——否则用户只看到最后一次失败。
        error.setLength(0)
        for (url in candidates) {
            for (attempt in 1..ATTEMPTS_PER_HOST) {
                val one = StringBuilder()
                if (downloadOne(url, tmp, target, one)) {
                    // 清单给了 sha256 就强校验：不一致说明文件损坏或被替换，换下一个源
                    if (remote.sha256.isNotEmpty() && !sha256Matches(target, remote.sha256)) {
                        val why = "sha256 校验失败（文件可能损坏或被替换）"
                        AppLog.d(TAG, "下载校验失败 $url 第${attempt}次: $why")
                        if (error.length > 0) error.append('\n')
                        error.append("$url 第${attempt}次：").append(why)
                        target.delete()
                        break
                    }
                    AppLog.d(TAG, "下载成功 $url 第${attempt}次")
                    return target
                }
                AppLog.d(TAG, "下载失败 $url 第${attempt}次: $one")
                if (error.length > 0) error.append('\n')
                error.append("$url 第${attempt}次：").append(one)
                if (lastFailurePermanent) {
                    // 403/404 换源才有意义，重试同一地址纯浪费时间。
                    AppLog.d(TAG, "确定性失败，跳过该源剩余重试: $url")
                    break
                }
                if (attempt < ATTEMPTS_PER_HOST) {
                    try {
                        Thread.sleep(RETRY_DELAY_MS)
                    } catch (_: InterruptedException) {
                    }
                }
            }
        }
        if (error.length == 0) error.append("下载失败")
        return null
    }

    /**
     * 上一次 [downloadOne] 的失败是否**确定性**（403/404/410 这类再试也不会变好的）。
     * 由外层循环读取：确定性失败立刻换源，不再把 ATTEMPTS_PER_HOST 次机会浪费在
     * 同一个必然失败的地址上——Gitee 对 >10MB 文件恒 403，arm64 包每次都要白试 3 次。
     */
    private var lastFailurePermanent = false

    /** 下载单个 URL 到 tmp 并改名为 target。成功返回 true，否则写 [error] 返回 false。 */
    private fun downloadOne(url: String, tmp: File, target: File, error: StringBuilder): Boolean {
        lastFailurePermanent = false
        return try {
            target.delete()
            // —— 断点续传：已有部分文件就带 Range 接着下（EdgeOne 实测支持 206）——
            var offset = if (tmp.exists()) tmp.length() else 0L
            if (offset in 1 until MIN_APK_BYTES) {
                tmp.delete()          // 太小，八成是上次的残渣
                offset = 0
            }
            val builder = Request.Builder().url(url)
            if (offset > 0) builder.header("Range", "bytes=$offset-")
            val resp = downloadClient.newCall(builder.build()).execute()
            try {
                if (resp.code() == 416) {
                    tmp.delete()
                    error.append("续传位置无效，已重置")
                    return false
                }
                if (!resp.isSuccessful) {
                    error.append("下载失败：HTTP ${resp.code()}")
                    // 4xx 是确定性拒绝：换源，不重试同一地址。
                    lastFailurePermanent = resp.code() in 400..499
                    return false
                }
                val body = resp.body()
                if (body == null) {
                    error.append("下载失败：响应为空")
                    return false
                }
                // 206 = 续传；200 = 服务端忽略 Range，必须从头写
                val append = resp.code() == 206 && offset > 0
                if (!append) {
                    tmp.delete()
                    offset = 0
                }
                var written = offset
                body.byteStream().use { input ->
                    java.io.FileOutputStream(tmp, append).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            written += n
                        }
                        output.flush()
                        output.fd.sync()
                    }
                }
                val total = if (append) {
                    val cr = resp.header("Content-Range") ?: ""
                    cr.substringAfterLast('/').trim().toLongOrNull() ?: -1L
                } else {
                    body.contentLength()
                }
                if (total > 0 && written < total) {
                    error.append("下载不完整：$written/$total（已保留，下次续传）")
                    return false          // 保留 tmp，下一轮 Range 续上
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                AppLog.d(TAG, "下载完成 $written 字节（续传起点 $offset）")
                true
            } finally {
                resp.close()
            }
        } catch (e: Exception) {
            error.append("下载异常：" + (e.message ?: e.javaClass.simpleName))
            false                          // 保留 tmp 供下次续传
        }
    }

    /**
     * 唤起系统安装器安装已下载的 APK。
     * @param abiFallbackReason 非空表示这次装的是「64 位进程被迫回落的 32 位包」
     *        （见 [Remote.abiFallbackReason]）；空 = 正常选包。
     * @return true 表示成功唤起安装器（不代表用户点了安装）；false 表示无法唤起/预检必失败。
     *
     * 注意：这里**不**检查 canRequestPackageInstalls()——小米等 ROM 上该 API 常年
     * 返回 false（即使「允许安装未知应用」已开），据此拦截会让用户永远装不上。
     * 直接唤起系统安装器，授权页由安装器自行弹出；失败再由调用方给分厂商引导。
     *
     * 2026-11-02 电视端兼容性增强（线上反馈「点更新没反应」「解析包错误」）：
     *  1. 拉起前先校验文件存在且非空——缓存可能被系统清理或写盘截断，否则用户
     *     只会看到安装器的「解析包错误」，误以为 App 坏了；
     *  2. content:// 失败后依次回退 ACTION_INSTALL_PACKAGE（API 14+）与
     *     file://（API 24 以下）——部分电视安装器只认文件路径；
     *  3. 带上 EXTRA_NOT_UNKNOWN_SOURCE：5.x/6.x ROM 不带会把「未知来源」
     *     直接判死，既不安装也不给授权入口。
     *
     * 2026-12 补强（审计 upgrade-chain-audit.md §P1-2「64 位包回落静默失败」）：
     *  1. 进函数即打一行 AppLog（包名/体积/进程位数/是否 ABI 回落）——旧实现只在
     *     startActivity 抛异常时记日志，拉起成功后系统报「应用未安装」
     *     （INSTALL_FAILED_NO_MATCHING_ABIS）时 App 侧一片空白，排查只能靠猜；
     *  2. 64 位专属设备（SUPPORTED_ABIS 里没有 armeabi-v7a/armeabi）装 32 位回落包
     *     **必然失败**，提前拦下并明确告知，不再让用户白点一次；
     *  3. 三条入口全失败时写 AppLog + Toast「安装被系统拦截，请允许安装未知来源」，
     *     UI 侧（[UpdateDialog]）另外补一次分厂商引导。
     */
    fun install(context: Context, apk: File, abiFallbackReason: String = ""): Boolean {
        val proc64 = is64BitProcess()
        AppLog.d(
            TAG, "开始安装 APK=" + apk.name + " 大小=" + apk.length() + "B" +
                    " 进程64=" + proc64 + " ABI回落=" + abiFallbackReason.ifEmpty { "否" }
        )
        if (!apk.isFile || apk.length() < MIN_APK_BYTES) {
            AppLog.d(TAG, "安装包不可用（不存在或小于 ${MIN_APK_BYTES}B）: " + apk.absolutePath)
            toast(context, "安装包不存在或已损坏，请重新下载")
            return false
        }
        if (abiFallbackReason.isNotEmpty() && proc64 && !deviceSupports32BitAbi()) {
            // 装上去也是 INSTALL_FAILED_NO_MATCHING_ABIS，直接说清楚，别让用户去点一次注定失败的安装
            AppLog.d(
                TAG, "拒绝安装：本机为 64 位专属（SUPPORTED_ABIS=" +
                        try {
                            Build.SUPPORTED_ABIS.joinToString("/")
                        } catch (_: Throwable) {
                            "?"
                        } + "），32 位包必报 NO_MATCHING_ABIS；原因：" + abiFallbackReason
            )
            toast(context, "本机只支持 64 位应用，请等待 64 位安装包发布")
            return false
        }
        val mime = "application/vnd.android.package-archive"

        val contentUri: Uri? = try {
            FileProvider.getUriForFile(context, context.packageName + ".fileprovider", apk)
        } catch (e: Exception) {
            AppLog.d(TAG, "FileProvider 取 URI 失败: " + (e.message ?: ""))
            null
        }

        // ① 常规入口：ACTION_VIEW + content://（Android 7+ 唯一合法方式）
        if (contentUri != null) {
            val view = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, mime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            }
            if (launch(context, view)) {
                afterLaunched(context, "content:// ACTION_VIEW", abiFallbackReason)
                return true
            }

            // ② 兼容入口：部分电视 ROM 只实现了 ACTION_INSTALL_PACKAGE
            val installPackage = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                setDataAndType(contentUri, mime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            }
            if (launch(context, installPackage)) {
                afterLaunched(context, "content:// ACTION_INSTALL_PACKAGE", abiFallbackReason)
                return true
            }
        }

        // ③ 老系统兜底：API < 24 还能把 file:// 交给别的应用。
        //    缓存目录在私有区，其它进程读不到，先复制到 App 专属外部目录
        //    （老系统外部存储世界可读，安装器能直接打开）。
        //    线上（MiTV4 / Android 6.0.1 / 2.0.18）实测：content:// 与
        //    ACTION_INSTALL_PACKAGE 双双 No Activity found，而外部目录复制又
        //    ENOENT（getExternalFilesDir 挂了但 files/update 子目录建不出来），
        //    三条路全断——用户永远停在旧版本。所以复制要多位置重试、并把「原始
        //    私有路径的 file://」也试一轮（部分电视安装器有系统权限，读得到私有目录）。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            val copied = copyToExternalDir(context, apk)
            if (copied != null) {
                val i = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(Uri.fromFile(copied), mime)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                }
                if (launch(context, i)) {
                    afterLaunched(context, "file:// 外部目录", abiFallbackReason)
                    return true
                }
            }
            // 最后再试原始私有路径：个别 ROM 的安装器以系统权限运行，读得到
            // /data/data，只是不认 content://。失败照旧走下面的提示。
            val raw = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.fromFile(apk), mime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            }
            if (launch(context, raw)) {
                afterLaunched(context, "file:// 私有缓存", abiFallbackReason)
                return true
            }
        }

        // 三条入口全断：旧实现只 Toast 一句就 return false，日志里什么都没有（P1-2）。
        // 现在把入口失败写进 AppLog，并按需求给一句可操作的提示；分厂商引导在 UpdateDialog。
        AppLog.d(
            TAG, "安装失败：content:// ACTION_VIEW / ACTION_INSTALL_PACKAGE / file:// " +
                    "三条入口全部拉不起来（ROM 拦截或被「未知来源」策略拦下）"
        )
        toast(context, "安装被系统拦截，请允许安装未知来源后重试")
        return false
    }

    /** 拉起成功后的统一收尾：留一行日志；ABI 回落包额外提示一次（系统随后可能弹「应用未安装」）。 */
    private fun afterLaunched(context: Context, entry: String, abiFallbackReason: String) {
        AppLog.d(TAG, "已唤起安装器（入口=$entry）")
        if (abiFallbackReason.isNotEmpty()) {
            AppLog.d(
                TAG, "注意：本次装的是 32 位包（$abiFallbackReason）；" +
                        "若系统随后提示「应用未安装」即为 INSTALL_FAILED_NO_MATCHING_ABIS"
            )
            toast(context, "正在安装 32 位包；若提示「应用未安装」，说明本机只支持 64 位应用")
        }
    }

    /** 本机是否还支持 32 位（armeabi-v7a / armeabi）原生库；64 位专属设备返回 false。 */
    private fun deviceSupports32BitAbi(): Boolean {
        val abis = try {
            Build.SUPPORTED_ABIS
        } catch (_: Throwable) {
            null
        }
        // 拿不到 ABI 列表时按「支持」处理：宁可照旧拉起安装器，也不要误拦正常设备
        if (abis == null || abis.isEmpty()) return true
        for (abi in abis) {
            if (abi.equals("armeabi-v7a", ignoreCase = true) || abi.equals("armeabi", ignoreCase = true)) {
                return true
            }
        }
        return false
    }

    /** 尝试拉起安装器；失败（无 Activity / ROM 拦截）时记日志并返回 false。 */
    private fun launch(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (e: Exception) {
        AppLog.d(TAG, "拉起安装器失败(" + intent.action + "): "
                + (e.message ?: e.javaClass.simpleName))
        false
    }

    /** API<24 兜底：把安装包复制到「别的进程读得到」的目录，逐个位置试。 */
    private fun copyToExternalDir(context: Context, apk: File): File? {
        val candidates = ArrayList<File>()
        try {
            context.getExternalFilesDir(null)?.let { base ->
                candidates.add(File(base, "update"))
                candidates.add(base)
            }
            context.getExternalCacheDir()?.let { candidates.add(it) }
        } catch (e: Exception) {
            AppLog.d(TAG, "外部目录枚举失败: " + (e.message ?: ""))
        }
        for (dir in candidates) {
            try {
                // 原实现只 apply { mkdirs() } 不看结果：MiTV4 上 files/update 建不出来，
                // 紧接着 open 就 ENOENT，整条兜底直接废掉。这里先确认目录真的在。
                if (!dir.isDirectory && !dir.mkdirs()) {
                    AppLog.d(TAG, "外部目录不可用（mkdirs 失败）: " + dir.path)
                    continue
                }
                val target = File(dir, apk.name)
                if (!target.isFile || target.length() != apk.length()) {
                    apk.inputStream().use { input ->
                        target.outputStream().use { out -> input.copyTo(out) }
                    }
                }
                if (target.isFile && target.length() == apk.length()) {
                    AppLog.d(TAG, "安装包已复制到可读目录: " + target.path)
                    return target
                }
                target.delete()
            } catch (e: Exception) {
                AppLog.d(TAG, "复制安装包到 " + dir.path + " 失败: " + (e.message ?: ""))
            }
        }
        return null
    }

    private fun toast(context: Context, msg: String) {
        try {
            android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
        } catch (ignored: Exception) {
        }
    }
}
