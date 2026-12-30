package com.houg.tv.net;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.util.Base64;

import com.houg.tv.sign.DeviceProfile;
import com.houg.tv.sign.DeviceRegister;
import com.houg.tv.sign.HgCrypto;
import com.houg.tv.sign.HostPool;
import com.houg.tv.sign.MediaCrypto;
import com.houg.tv.sign.PlaybackSigner;
import com.houg.tv.sign.PlaybackSignerV5;
import com.houg.tv.sign.SignConfig;
import com.houg.tv.sign.SignedRequest;
import com.houg.tv.util.AppLog;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.URL;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * HG短剧网络层（分类 / 详情 / 播放 / 搜索）。
 * 分类/详情走 App 版接口（X-Gorgon 签名），失败回退网页版（免签名）；
 * 搜索/榜单走网页版；播放只走 App 版 multi_video_model——网页版公开直链
 * 只覆盖前几集（accessible_episode_cnt 恒为 3），会误导用户「该集不免费」，
 * 已整体移除（2026-11-01，BUG-128 复盘决策：目标是全剧集免费）。
 * 兼容 Android 4.0（API 14）：OkHttp 3.12.13 + 系统 org.json，避开 StandardCharsets（API 19）。
 */
public final class NetClient {

    /** 网页版（搜索用） */
    private static final String WEB_SITE = "https://h\u006fnggu\u006fd\u0075anju.c\u006fm";

    /**
     * 「本机设备身份不被HG接口放行」的播放失败提示（App 通道全部 200 空 body，
     * 自动换新身份重试后仍如此时给出）。文案按「能自救的动作」分层，
     * 不让用户以为是内容没上线。
     *
     * BUG-114：同时作为 PlayerActivity 显示「重试」按钮的判定依据（按字符串相等）。
     * 该场景下手动重试会走同一条取流重试链；换身份已降级为「多轮退避仍全空」时的
     * 最后手段（真机日志实证空 body 多为瞬时抖动，重试即可恢复，见 BUG-127）。
     */
    public static final String DEVICE_IDENTITY_FAILED_MSG =
            "HG接口未放行本机（已自动重试多轮，仍失败，不是该集没上线）。"
                    + "请检查电视网络后点下方「重试」（遥控器按确定键）再播一次；"
                    + "若反复出现，等几分钟再试通常可恢复。";

    /**
     * 该集只下发了 bytevc2，而 bytevc2 是字节自研的 ByteVC2（H.266/VVC 家族）编码，
     * Android 侧没有任何可用解码器（连第三方播放器也标为不可播），确实没有可播档位。
     *
     * <p>正常路径不会走到这里：取流地址会被改写成 {@code codec_type=1}（h265_hvc1）
     * 拿 HEVC，见 {@link #preferHevcCodec(String)}。只有服务端连 h265 都没有时才兜底报这句。
     */
    private static final String AV1_ONLY_MSG =
            "该集片源只有 VVC（bytevc2）编码，本机无法播放，请换一集或反馈给开发者";

    private static final Charset UTF8 = Charset.forName("UTF-8");

    private static final MediaType JSON_TYPE = MediaType.parse("application/json; charset=utf-8");

    private static final String WEB_UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 18_7 like Mac OS X) AppleWebKit/605.1.15 "
                    + "(KHTML, like Gecko) Version/26.6 Mobile/15E148 Safari/604.1";

    /**
     * 桌面 UA：网页端按 UA 分档发「免费集配额」——移动 UA 只给前 3 集，
     * 桌面 UA（或不发 UA）给 5 集。详情页必须用桌面 UA，否则第 4/5 集连 vid
     * 都拿不到（历史注释「accessible_episode_cnt 恒为 3」就是移动 UA 测出来的）。
     */
    private static final String WEB_UA_DESKTOP =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    private static final Pattern ROUTER_DATA = Pattern.compile(
            "(?s)(?:window\\.)?_ROUTER_DATA\\s*=\\s*");

    /** 无效集数文案：「全0集 / 共0集 / 更新至0集」（数据源偶发把集数置 0）。 */
    private static final Pattern ZERO_COUNT_REMARK = Pattern.compile("(?:^|[^0-9])0+集");

    /* ---- 榜单（网页版 /rank/&lt;board&gt;，与搜索同站，免签名） ---- */

    /** 榜单形态一：mergeLoaderData 脚本，data-fn-args 用双引号包裹（多数榜单）。 */
    private static final Pattern RANK_FN_ARGS_DQ = Pattern.compile(
            "(?s)data-fn-args=\"(\\[.*?\\])\"");

    /** 榜单形态二：run-router-data-fn 脚本，data-fn-args 用单引号包裹（部分榜单）。 */
    private static final Pattern RANK_FN_ARGS_SQ = Pattern.compile(
            "(?s)data-fn-args='(\\[.*?\\])'");

    /** 榜单每页条数（服务端固定 20，用于校验 rank 区间）。 */
    private static final int RANK_PAGE_SIZE = 20;

    /** 榜单最大页码（服务端分页上限）。 */
    private static final int RANK_MAX_PAGE = 500;

    private static final String TAG = "NetClient";

    /**
     * 单次 App 请求最多尝试的域名数。
     *
     * <p><b>必须是整个域名池</b>（原先写死 3，而池里有 6 个）。线上日志显示：某个域名
     * 的「空 body」是<b>按 path 维度</b>出现的（同一 host 上 catalog/detail 正常但
     * multi_video_model 返回空），因此一次只轮询一半域名时，恰好全踩在坏域名上就会
     * 报「HG App 接口未返回有效数据」——而下一轮换起点后同一集又能播（用户反馈
     * 「有的能看有的不能看」「看几集后突然不行」的真因）。
     * 连接超时已压到 8s，全池 6 个最坏约 48s，且失败域名会被游标跳过，实际远小于此。
     */
    private static final int APP_HOST_ATTEMPTS = 6;

    /** 单个域名返回「200 但空 body」时，在本域名上再试的次数（共 [EMPTY_BODY_RETRIES]+1 次）。 */
    private static final int EMPTY_BODY_RETRIES = 1;

    /* ---- 空体（HTTP 200 len=0）专用重试预算：2026-12-29 32 位真机取流专项 ---- */

    /**
     * 空体专用重试总开关。置 false 即回滚到「单发 + 旧 AP 列表长等之后」的老行为，
     * 不用改代码、不用 revert（rollback 只翻这一个布尔）。
     */
    private static final boolean HG_EMPTY_RETRY_ENABLED = true;

    /**
     * 空体专用重试的次数上限（默认 48，硬上限 {@link #HG_EMPTY_RETRY_HARD_CAP}）。
     *
     * <p><b>为什么是 48</b>：真机日志 {@code _crashlogs2/fr4k4bgqfr.txt:97-98} 记录同一集
     * <b>连续 24 次</b> {@code HTTP 200 len=0} 后第 25 次拿到 {@code len=18914} 并成功
     * （{@code 取流成功 round=3 空body=24}）。也就是服务端是<b>概率性放行</b>，不是永久拒绝；
     * 旧预算（每域名仅 1 次 {@link #EMPTY_BODY_RETRIES}，且 25s 总预算里大半喂给 AP 列表长等）
     * 根本撞不到第 25 次。48 = 已观测必要次数 24 × 2 余量。
     */
    private static final int HG_EMPTY_RETRY_MAX = 48;

    /** 空体重试次数硬上限：调参时别越过它（单次空体约 0.1~0.3s，打太多会进风控）。 */
    private static final int HG_EMPTY_RETRY_HARD_CAP = 96;

    /**
     * 空体重试的总时长上限（ms），从进入重试时开始算，<b>独立于</b>父级 App 通道预算。
     *
     * <p>自带预算的理由与 {@link #SELF_HEAL_BUDGET_MS} 同款：空体重试往往在父预算
     * （{@link #APP_CHANNEL_BUDGET_MS}=25s）快耗尽时才真正需要打满，复用父 deadline
     * 等于永远打不满 48 次。
     */
    private static final long HG_EMPTY_RETRY_BUDGET_MS = 45_000L;

    /** 空体重试指数退避基数（ms）：200 → 400 → 800 → 1600 → 封顶 2000。 */
    private static final long HG_EMPTY_BACKOFF_BASE_MS = 200L;

    /** 空体重试退避上限（ms）。 */
    private static final long HG_EMPTY_BACKOFF_MAX_MS = 2_000L;

    /** 空体重试退避抖动比例（±30%）：多端同打时错开，避免同步撞同一个边缘节点。 */
    private static final double HG_EMPTY_JITTER_RATIO = 0.30d;

    /** 空体重试里「还值得再发一次」所需的最低剩余预算（ms）。 */
    private static final long HG_EMPTY_MIN_SEND_MS = 1_200L;

    /**
     * 连续空体达到这个数就切「放行边缘」快节奏：退避砍到 1/4（仍留 ±30% 抖动）。
     *
     * <p>算过账：按 200/400/800/1600/2000 的慢节奏，45s 预算只够约 22~25 轮，
     * 而证据要求撞到第 25 轮才有戏 —— 差一点点就打不完。真机日志显示连空 24 次时
     * 服务端已在「放行边缘」，此时再等 2s 只是浪费预算，故 8 次后压到 200ms 级，
     * 48 轮可落进 45s（≈38s）。
     */
    private static final int HG_EMPTY_FASTPATH_EMPTIES = 8;

    /**
     * 空体重试轮换用的主机（a/b 交替；两者都在真机日志里出现过）。
     *
     * <p>X-Gorgon/Medusa 只绑 path+query+body，<b>不绑 host</b>（见 {@code HostPool} 类注释），
     * 所以同一份签名可以换主机重放，换主机是「零成本换一条边缘链路」。
     * 日志里 {@code api5-normal-hl} 也成功过；要扩池只改这个数组即可（长度自动参与轮换）。
     */
    private static final String[] HG_EMPTY_HOSTS = {
            "https://api5-normal-sinf\u006fnlinea.fqn\u006fvel.com",
            "https://api5-normal-sinf\u006fnlineb.fqn\u006fvel.com"
    };

    /* ---- legacy 兜底（player/multi_video_model/v1 + 自研签名链）：2026-12-29 32 位取流专项 ---- */

    // legacy 路由不需要 metasec 6 对签名：46 份线上日志里 2520 条真实取流请求中，
    // 7 条成功全部落在 player/multi_video_model/v1（nizdo1b2ni.txt / UNT403HS 2 条 len≈4400；
    // tszepkvots.txt / AOSP on p331 5 条 len≈26600），而 video_model/v1(v5) 在 32 位机上 1198 空 / 53 成功。
    // 置 false 即退回「v5 空 → 直接 v1」的老顺序，不用改代码。
    private static final boolean HG_LEGACY_FALLBACK_ENABLED = true;

    // legacy 单发的最低剩余预算（ms）：不够就不发，把预算留给 v1 与自研链（与 SINGLE_SEND_MIN_MS 同量级）。
    private static final long HG_LEGACY_MIN_SEND_MS = 6_000L;

    // legacy 路由路径：等价于 endpoints.json 的 v5_playback_multi_root。
    // 写死是有意的 —— endpoints.json 是发版契约（本任务硬约束：不许改它）。
    private static final String HG_LEGACY_PATH = "/novel/player/multi_video_model/v1/";

    // 把 v5 空体后的「自研链重打」从单发内部挪到本轮最末（v1 之后）。
    // 线上 32 位包里 msSigned 恒 false，这一支结构上不可达；只有 metasec 可用机型才生效。
    private static final boolean HG_V5_SELF_SIGN_LAST = true;

    /**
     * App 播放通道的**总耗时预算**（BUG-107）。
     *
     * <p>最坏路径是 6 域名 × 2 轮 × 2 次 + legacy = 25 次请求，单次 connect 8s /
     * read 20s，理论上能把起播拖到分钟级（电视端用户只会看到一直转圈）。
     * 超过预算直接放弃 App 通道并把真实错误上抛（网页直链兜底已移除）——
     * 把时间留给上层给用户一个明确结果。
     */
    private static final long APP_CHANNEL_BUDGET_MS = 25_000L;

    /**
     * 签名自愈（{@link #signatureSelfHeal}）自带的总预算（ms）。
     *
     * <p><b>为什么必须自带</b>：自愈是在 App 通道预算已经耗尽之后才被调用的（它是最后一搏），
     * 若复用父 deadline 就等于永远不跑；若完全不管预算，40 个候选 ×（首发 0.3s + AP 白等
     * 23.5s + 自研链重打 28s）≈ 51.9s，合计 ≈ 2076s ≈ 34.6 分钟，正是线上「一直转圈然后
     * 起播失败」的主因。
     */
    private static final long SELF_HEAL_BUDGET_MS = 12_000L;

    /** 自愈里试一个候选所需的最低剩余预算（ms）：一个 fast-fail 请求的量级。 */
    private static final long SELF_HEAL_CANDIDATE_MIN_MS = 1_500L;

    /**
     * 预算耗尽后的「最小兜底通道」（P0，2026-12-29，依据 docs/qa/32bit/retry-budget-audit.md）。
     *
     * <p><b>为什么必须留</b>：审计实测一次失败播放外发 56 次请求，直接原因是 25s 预算在 v5
     * 阶段耗尽后 {@code break outer}，v1 旧通道兜底与救援矩阵全部被跳过——用户既没拿到流，
     * 也没走到唯一可能成功的旧通道。这里在预算死亡后<b>只补 1 次</b> v1（不参与任何重试循环），
     * 超时 6s，确保「最后一条兜底通道」不会被预算检查误杀。
     */
    private static final boolean HG_BUDGET_LAST_RESORT = true;

    /** 预算耗尽兜底 v1 的单次调用超时（ms）：只发 1 次，6s 内出结果，不再拖长起播。 */
    private static final long HG_BUDGET_LAST_RESORT_TIMEOUT_MS = 6_000L;

    /**
     * 签名自愈的硬上限（ms）。依据 retry-budget-audit.md：原 12s 自愈排在 v1 兜底之前，
     * 必然把 25s 预算吃光。现在自愈只在 v1/legacy/救援之后执行，且总耗时 ≤3s。
     */
    private static final long HG_SELFHEAL_MAX_MS = 3_000L;

    /**
     * 空体后是否「先走 legacy/v1，再最多 1 次自研链重打 v5」（P0，默认 true）。
     *
     * <p>依据 retry-budget-audit.md：同一 v5 URL 被 48 次空体重试 + 每轮内部换栈打到 13~14 次，
     * 而 18 条 v5 路由对同一 vid 是结构等价的。true 时每条 v5 URL 只发 1 次（空体即转 v1），
     * 自研链只保留 1 次「延迟重打」；false 回滚到旧的 48 次空体重试
     * （{@link #playbackPostV5RetryEmpty}）。
     */
    private static final boolean HG_EMPTY_DEFER_V1 = true;

    /**
     * 每一轮取流允许发出的播放请求硬上限（超过立即终止，见 {@link #hgPlayReqTake}）。
     *
     * <p>依据 retry-budget-audit.md：修前代码上限 378、实测 56，9 条 detail 路由每轮 18 次、
     * 每条空体路由再打一次自研链 18 次、自愈盲试 field21 18 次。这里把「每轮」钉死在 20，
     * 另加 1 次预算兜底 v1（见 {@link #HG_BUDGET_LAST_RESORT}，不占本轮额度）。
     */
    private static final int HG_PLAY_MAX_REQUESTS = 20;

    /** 一次取流内的播放请求计数（c[0]=本轮、c[1]=累计；null = 不在取流上下文）。 */
    private static final ThreadLocal<int[]> HG_PLAY_REQ = new ThreadLocal<>();

    /** 取流上下文开关：false 时 {@link #hgPlayReqTake} 自动空操作，避免内容接口被误计/误伤。 */
    private static final ThreadLocal<Boolean> HG_PLAY_ACTIVE = new ThreadLocal<>();

    /** 空体后挂起的自研链重打现场：等 v1/legacy 走完再发，保证顺序且只发 1 次。 */
    private static final class HgDeferredV5 {
        String url;
        LinkedHashMap<String, String> headers;
        byte[] body;
        long deadline;
    }

    private static final ThreadLocal<HgDeferredV5> HG_DEFERRED_V5 = new ThreadLocal<>();

    /** 请求数硬闸：继承 Error 而不是 Exception，确保不被兜底链里的 catch(Exception) 吞掉。 */
    private static final class HgReqCapError extends Error {
        final String stage;

        HgReqCapError(String stage) {
            super("HG_BUDGET 请求数超过 " + HG_PLAY_MAX_REQUESTS + "（" + stage + "）");
            this.stage = stage;
        }
    }

    /** 预算不足导致「请求没发出去」：不计空体，由调用方计 skipped_budget。 */
    private static final class HgBudgetSkipException extends Exception {
        HgBudgetSkipException(String stage) {
            super("HG_BUDGET skip " + stage);
        }
    }

    /** v1 业务码异常：与网络异常分开计数，不再把业务错算成网络错、也不再砍重试轮次。 */
    private static final class V1BizException extends RuntimeException {
        final int bizCode;

        V1BizException(int bizCode) {
            super("播放接口业务码 " + bizCode);
            this.bizCode = bizCode;
        }
    }

    /** 当前线程本次取流累计发出的播放请求数（跨轮累计，仅用于日志）。 */
    private static int hgPlayReqCount() {
        int[] c = HG_PLAY_REQ.get();
        return c == null ? 0 : c[1];
    }

    private static void hgPlayReqTake(String stage) {
        hgPlayReqTake(stage, false);
    }

    /**
     * 记录一次即将发出的播放请求；<b>本轮</b>超过 {@link #HG_PLAY_MAX_REQUESTS} 立即终止。
     *
     * @param bypassCap 预算耗尽后的最后 1 次兜底 v1 不受硬闸约束（它本来就是为了越过预算限制）
     */
    private static void hgPlayReqTake(String stage, boolean bypassCap) {
        if (!Boolean.TRUE.equals(HG_PLAY_ACTIVE.get())) return;
        int[] c = HG_PLAY_REQ.get();
        if (c == null) return;
        if (!bypassCap && c[0] >= HG_PLAY_MAX_REQUESTS) {
            AppLog.INSTANCE.e(TAG, "HG_BUDGET 请求数硬闸触发 round_count=" + c[0]
                    + " total=" + c[1] + " cap/round=" + HG_PLAY_MAX_REQUESTS
                    + " stage=" + stage, null);
            throw new HgReqCapError(stage);
        }
        c[0]++;
        c[1]++;
    }

    /** 进入 legacy preload 兜底阶段所需的最低剩余预算（ms）：一次 appPost 最坏 6 域名 × 2 = 12 个 HTTP。 */
    private static final long LEGACY_PHASE_MIN_MS = 6_000L;

    /** 进入救援矩阵单个组合所需的最低剩余预算（ms）。 */
    private static final long RESCUE_COMBO_MIN_MS = 8_000L;

    /** fallback_api 第二跳（{@link #getPlaybackText}）的硬上限（ms）：3 次尝试 × 裸 client 28s = 84s 太贵。 */
    private static final long FALLBACK_TEXT_BUDGET_MS = 15_000L;

    /** 发单个 HTTP 所需的最低剩余预算（ms）：裸 client 单请求最坏 8s+20s=28s，留 3s 即「还值得发一次」。 */
    private static final long SINGLE_SEND_MIN_MS = 3_000L;

    /** metasec AP 列表采集的等待上限（native 定时器，实测约 17.5s 触发一次）。 */
    private static final long METASEC_APLIST_MAX_WAIT_MS = 25_000L;

    /**
     * 空体后「快速探测 AP 列表就绪」的上限（ms）。2026-12-29 起取代 25s 长等。
     *
     * <p><b>为什么砍到 1.5s</b>：17 份线上日志里 {@code awaitApListReady -> false} 反复出现
     * （{@code 21vuxhlt21/dxg9eqyfdx/l91yhhmol9/uhmlgpl2uh/xqbbpp1oxq/...}），
     * 真机一次 {@code -> false} 要白等 7.8s / 20.6s（fr4k4bgqfr.txt:693、:756），
     * 这段等待在生产上基本只是把预算从空体重试嘴里抢走。未就绪直接继续即可。
     */
    private static final long HG_APLIST_PROBE_MS = 1_500L;

    /** AP 列表「快速探测」开关：false 时回滚到旧的 {@link #METASEC_APLIST_MAX_WAIT_MS} 长等。 */
    private static final boolean HG_APLIST_FAST_PROBE = true;
    /**
     * AP 列表等待是否「不阻塞首帧」（2026-12-29）。
     *
     * <p><b>为什么必须改</b>：真机日志里 {@code apListReady=false} 从未变 true（MI PAD 样本
     * MetasecSigner.getToken 228 次里 178 次 null；历史 17 份日志 0 次 true），
     * {@link #METASEC_APLIST_MAX_WAIT_MS} 于是让每个空体路由白等 ≈21s（日志
     * {@code waitMs=20889}），等完只剩 ~3s，后续每个请求都撞上
     * 「取流预算耗尽，放弃阶段 v5Send(首发) | 剩余=2946ms 需要>=3000ms」。
     *
     * <p>{@code true} = 只在预算宽裕时短等 {@link #AP_WAIT_NOBLOCK_MAX_MS}，等不到立刻放行
     * （AP 采集在 :signer 进程后台继续，后续重试轮次自然用上，不需要在这里额外等）；
     * {@code false} = 逐字节回旧行为（见 {@link #waitApListAndResignLegacy}），用于线上复现对照。
     */
    private static final boolean AP_WAIT_NOBLOCK = true;

    /** noblock 路径下 AP 列表的最长等待（ms）：够一次 native 采集轮询，又不吃掉首帧预算。 */
    private static final long AP_WAIT_NOBLOCK_MAX_MS = 2_500L;

    /**
     * noblock 路径愿意留给「等 AP」的预算余量底线（ms）：剩余预算减掉它还不够就不等（mode=skip）。
     * 6000 ≈ 一次 fast-fail 请求 + 换自研链重打的最低成本——等完还得发得出去才有意义。
     */
    private static final long AP_WAIT_NOBLOCK_SAVE_MS = 6_000L;

    /**
     * AP 列表未就绪时，<b>本次首发直接走 builtin 自研签名链</b>（2026-12-29 离线取证结论）。
     *
     * <p><b>依据</b>：apList 采集只在 {@code :signer} 子进程里跑（只有 SignerService 调
     * {@code MetasecSigner.init/sign}），主进程的
     * {@link com.houg.tv.sign.metasec.MetasecSigner#isApListReady()} 因此恒为 false；旧逻辑
     * 不读这个标志就首发 metasec，等于永远拿「签名器未就绪」去撞 HTTP 200 空体。而「等 AP」
     * 又排在空体之后，{@code remain = deadline - now - (SINGLE_SEND_MIN_MS+1000)}，预算紧的
     * 32 位设备 {@code remain<=0} 时一毫秒都不等 —— 同一 did、同一秒实测：metasec
     * {@code len=0}（{@code _cloud_logs/z9qlxminz9.txt:441/443}），切 builtin 立刻
     * {@code len=4648(gunzip 26418)}（同文件 {@code :449/450}）。
     *
     * <p>{@code true} = 未就绪时首发直接 builtin，不在取流预算里等 AP（AP 采集照常在启动/预取
     * 阶段继续，等待逻辑原样留给「确实发过 metasec」的空体路径）；
     * {@code false} = 一键回滚到「metasec 先发、空体后再等 AP 列表」。
     */
    private static final boolean HG_APLIST_BUILTIN_FIRST = true;

    /**
     * 首播前等待 metasec 初始化完成的上限（ms）。
     * 线上 2.4.1.5 日志：冷启动时后台 init 线程与首播并发，INIT DONE 尚未出现
     * 就用未就绪的 native 句柄签出 200 空体，反复重签把 25s 预算烧光；
     * 用有界等待（最长 3s）把 init 让到前面，避免半初始化签名污染整次取流。
     */
    private static final long METASEC_INIT_WAIT_MS = 3_000L;

    /**
     * 独立签名进程（:signer）一次往返的上限（ms）。
     * 子进程要跑 init + sign，冷启动首次约 1~3s；上限 8s 是为了「崩了别拖住首播」——
     * 超时按死亡处理，直接回自研链，用户最多多等一瞬，不会黑屏半分钟。
     */
    private static final long ISO_SIGN_MAX_MS = 8_000L;

    // ─────────────────── 签名头对数闸门（pairs/headers，2026-12-29） ───────────────────
    /**
     * 签名头对数闸门总开关。
     *
     * <p>起点事实（17 份真机日志全量统计，不是抽样）：`PLAYBACK-V5 signer=metasec
     * headers=20 pairs=5` 的请求 <b>181/181 全部 HTTP 200 但 len=0（空体）</b>；
     * 只有 `headers=21 pairs=6` 的请求才可能拿到正常 body，成功样本（`_wd.txt`、
     * `lz20k1m7lz.txt`）无一例外全是 pairs=6。也就是说 5 对头在发出去之前就注定白打。
     *
     * <p>这个开关把「不足 6 对就别直接发」做成发送前的不变量：先按 400ms 间隔重取签名
     * （最多 3 次、总窗口不超过 3s），仍不足才降级发送，并只留一行
     * `HgPairs insufficient pairs=N reason=…` 的计数足迹（不含任何签名值）。
     */
    private static final boolean PAIRS6_GUARD_ENABLED = true;

    /**
     * 空体后「先重取 metasec 6 对头、自研链只作最后一步」开关（与上面同一份证据）。
     *
     * <p>当前顺序是「空体 → 回退自研 → 再不行才别的」，但 5 对头必空体，直接换栈等于
     * 再白打一次，还把「签名源没修好」的事实掩盖成「自研链也不行」。
     */
    private static final boolean PAIRS6_REFETCH_BEFORE_FALLBACK = true;

    /** 官方 metasec 安全头个数：X-Argus/X-Gorgon/X-Helios/X-Khronos/X-Ladon/X-Medusa。 */
    private static final int PAIRS6_MIN_PAIRS = 6;

    /** 不足 6 对时的重取次数 / 每次间隔 / 总时间窗：故意做短，不许复现「转圈 20s 才失败」。 */
    private static final int PAIRS6_RESIGN_TRIES = 3;
    private static final long PAIRS6_RESIGN_GAP_MS = 400L;
    private static final long PAIRS6_RESIGN_WINDOW_MS = 3_000L;

    /** 单次重取签名交给 native 的上限：超过 3s 窗口的一半就不该再试，宁可直接降级发送。 */
    private static final long PAIRS6_RESIGN_SIGN_MAX_MS = 2_500L;

    /**
     * 空体可诊断化总开关（fix/emptybody-diag）。
     *
     * <p>置 false：不打 {@code HgEmptyBody} / {@code HgSignChain} 日志，也不做「真实 ABI」
     * 受控重试，回到 main 的纯空体路径（首发空体 → AP 就绪重签 → 换自研链）。
     * 只是一行日志 + 一次夹在 deadline 内的重试，默认开；现场要排除「诊断本身干扰时序」时翻它。
     */
    private static final boolean EMPTY_BODY_DIAG_ENABLED = true;

    /**
     * 空体后「真实 ABI」受控重试的硬上限（ms）。
     *
     * <p>只在 {@code host_abi} 还是写死值、而本机 {@code Build.SUPPORTED_ABIS[0]} 与之不同时
     * 触发，用来区分「ABI 被网关拒」与「签名/身份被拒」。它跑在既有 3 轮重试的 deadline
     * <b>之内</b>（取 {@code min(deadline, now+8s)}），所以绝不放大首播总耗时。
     */
    private static final long REALABI_RETRY_MAX_MS = 8_000L;

    /** 取流 query 里写死的 host_abi（见 {@link #playbackPostV5} 的档案段）：重试的判定基准。 */
    private static final String HARDCODED_HOST_ABI = "arm64-v8a";

    /**
     * 是否允许「取流全空 body 时轮换设备身份」。
     * 2026-12-04 关掉：服务端已对新注册身份一律回 200 空 body（台架 12 组组合全空），
     * 轮换只会把还能用的老身份换成必空的新身份（2.3.7 全量崩的直接原因）。
     * 等确认新身份的信任条件恢复后再打开。
     */
    private static final boolean IDENTITY_ROTATION_ENABLED = false;

    /** 只允许切「已养熟」的备用身份（注册超过 6 小时）；新注册身份必空。 */
    private static final long AGED_IDENTITY_MIN_AGE_MS = 6L * 60 * 60 * 1000;

    /** 最近一次空包/失败的 vid（自动对拍用） */
    private static volatile String lastBlockedVid = "";

    /** 本进程是否已尝试过签名参数自愈（每进程一次，避免反复扫候选）。 */
    private static final java.util.concurrent.atomic.AtomicBoolean selfHealTried =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    /** 自动对拍报告：写进日志，用户上传一次即可定位 */
    private static volatile String lastDiagReport = "";
    private static volatile long lastDiagAt = 0L;
    private static final long DIAG_INTERVAL_MS = 6 * 3600_000L;


    /**
     * 取流串行锁（HGTV 1.3.6.2 的 M0 信号量同款）：同一时刻只允许一个取流请求链在跑。
     *
     * <p>预取（详情页预热）与起播会并发调 fetchVideoModel；并发打同一批取流接口
     * 等于自己把请求频率翻倍，最容易触发风控。锁内已带总预算，排队不会无限等待。
     */
    private static final Semaphore MODEL_FETCH_LOCK = new Semaphore(1, true);

    /** 网页版请求（榜单/搜索/详情）的尝试次数。域名单次成功率约六成，重试可推到 95%+。 */
    private static final int WEB_ATTEMPTS = 3;

    /** 网页版重试的基础退避（ms），第 n 次重试等待 BASE_RETRY_BACKOFF_MS×n。 */
    private static final long WEB_RETRY_BACKOFF_MS = 300L;

    /**
     * 榜单「解析级」重试次数。
     *
     * <p>{@link #getText(String)} 内部已有 3 次传输层重试（非 200 / 空 body / 异常），
     * 但实测榜单页仍有约 8% 的请求返回 <b>HTTP 200 + 0 字节</b>且偶发解析失败；
     * 这些情况原先直接抛错 → 榜单页白屏，用户只能反复退出重进（「刷新好几次才进去」）。
     * 这里把「抓取 + 解析 + 校验」整体再重试一轮，配合缓存兜底即可消除该现象。
     */
    private static final int RANK_FETCH_ATTEMPTS = 2;

    /** 榜单解析级重试的退避基数（ms）。 */
    private static final long RANK_RETRY_BACKOFF_MS = 400L;

    /** 榜单缓存条数上限（boardId#page 维度）。 */
    private static final int RANK_CACHE_MAX = 24;

    /** 榜单缓存最长保留时长：一天内的旧榜单也比白屏有用。 */
    private static final long RANK_CACHE_TTL_MS = 24L * 60 * 60 * 1000;

    /* ---- 搜索增强（突破网页搜索页固定 10 条的限制） ---- */

    /** 搜索建议接口的 app_id（与网页版一致）。 */
    private static final String SUGGEST_APP_ID = "8662";

    /** 建议接口请求条数（服务端实际上限约 20）。 */
    private static final int SEARCH_SUGGEST_COUNT = 50;

    /** 官方全库搜索接口（/reading/bookapi/search/tab/v/）请求条数。 */
    private static final int SEARCH_OFFICIAL_COUNT = 50;

    /**
     * 官方搜索最多翻页数（上限，实际页数由「空页即停」与 {@link #SEARCH_LEGS_DEADLINE_MS}
     * 的剩余预算决定）。实测每页条数并不固定：offset=0 只回约 6 条，offset=6 却一次回约 40 条，
     * 之后迅速衰减到 0；服务端 {@code has_more} 会一直为 true，所以只靠页数上限翻到底会白烧时间。
     */
    private static final int SEARCH_OFFICIAL_MAX_PAGES = 8;

    /**
     * 发起下一页官方搜索前，至少还要剩余的时间预算（ms）。
     *
     * <p>实测官方搜索单页耗时 1.3~3.1s；剩余不足时不再发下一页，避免白烧时间。取值 2500
     * 是「页面偏快时多翻一页」与「快到预算仍会超时」之间的折中——即使真的翻超，
     * {@link #awaitOfficial} 也会保住已取到的部分，不会整条腿归零。
     */
    private static final long SEARCH_OFFICIAL_PAGE_MIN_MS = 2500L;

    /**
     * 官方腿在<b>流式</b>搜索（{@link #search(String, SearchSink)}）下的独立预算（ms）。
     *
     * <p>调用方挂了 {@code sink} 就能边翻边看到结果，首屏不再等这条腿，因此这里可以把预算
     * 放宽到超过 {@link #SEARCH_LEGS_DEADLINE_MS}。
     *
     * <p>探针实测（4 个关键词）：第 2 页约 4.7~5.5s 到齐（大头 40+ 条），第 3 页约
     * 8.1~8.7s 再补 1~15 条，第 4 页起恒定 0 条却仍要烧 3s。故取 9500ms：刚好够第 3 页，
     * 又不会发出注定为空的那一页。不挂 {@code sink} 的同步调用仍按 7s 老预算，行为不变。
     */
    private static final long SEARCH_OFFICIAL_STREAM_BUDGET_MS = 9500L;

    /**
     * 搜索三路（官方全库搜索 / 建议接口 / 网页搜索页）并行时的总预算（ms）。
     *
     * <p>实测 h\u006fnggu\u006fd\u0075anju.c\u006fm 的路由页（/search、/rank、/）约 50% 的请求会挂起
     * 20~30s，只有 {@code /incent_resource/suggestion} 稳定（&lt;300ms）。原先两路串行，
     * 网页页又叠加 callTimeout 12s × 3 次传输重试 × 2 轮解析重试，一次搜索最坏要
     * ~50s 才出结果（用户看到的「一直转圈」）。并行 + 总预算后最坏 7s 出结果。
     */
    private static final long SEARCH_LEGS_DEADLINE_MS = 7000L;

    /** 搜索专用客户端的单次调用超时（s）：挂起的路由页 5s 内放弃，不再等满 12s。 */
    private static final int SEARCH_CALL_TIMEOUT_S = 5;

    /** 详情页「相关推荐」最多展示几条。 */
    private static final int DETAIL_RELATED_MAX = 12;

    /* ==================== 详情端点参数形状修正（DETAIL_PARAM_FIX） ==================== */

    /**
     * 详情类端点参数形状修正开关。
     *
     * <p>背景（2026-12-29 桌面直连实测，证据见 {@code docs/qa/32bit/fix32-detail-param.md}）：
     * {@code /novel/player/video_detail/v1/}、{@code /novel/player/multi_video_detail/v1/}、
     * {@code /novel/player/multi_video_detail/preload/v1} 三个端点只认<b>单数</b> {@code series_id}
     * （字符串），只返回剧集元数据（{@code data.video_data}，没有 video_model）：
     * <pre>
     *   {"video_id":"..."}       -> 100001 "series_id invalid, param:"   (video_detail)
     *   {"video_id":"..."}       -> 100001 "series_ids invalid"          (multi_video_detail)
     *   {"series_ids":["..."]}   -> 100001 "series_ids invalid"          (服务端只认单数)
     *   {"series_id":"..."}      -> code 0 + 约 16KB 元数据               (正确形状)
     * </pre>
     *
     * <p>而 endpoints.json 的 {@code v5_playback_video_detail} / {@code v5_playback_multi_detail} /
     * {@code v5_playback_detail_preload} 把这三个端点列进了 v5 播放候选，播放链路只有 {@code video_id}，
     * 于是每次起播都拿播放体去打详情端点，被服务端按 100001 拒掉（线上 6 机型累计 427 次）。
     *
     * <p>{@code true}：播放链路遇到详情端点，有 series_id 就按正形发一次（元数据里若带
     * video_model 也能直接用），没有则跳过；{@code false}：保留修复前的旧路径（播放体直发），
     * 便于 A/B 对照。
     */
    static final boolean DETAIL_PARAM_FIX = true;

    /**
     * 进程内只发一次「正形探测」：详情端点只回元数据、给不出流，没必要每次起播都多打一个
     * 18KB 请求；但留一次在线上日志里，证明修复后的形状确实被服务端接受（不会再出现 100001）。
     */
    private static volatile boolean detailShapeProbed = false;

    /** 诊断日志用：去掉 query 的 URL（不打印 device_id / iid / _rticket 等敏感值）。 */
    private static String v5Path(String url) {
        if (url == null) return "";
        int q = url.indexOf('?');
        String base = q < 0 ? url : url.substring(0, q);
        int p = base.indexOf("://");
        if (p >= 0) {
            int s = base.indexOf('/', p + 3);
            base = s < 0 ? base : base.substring(s);
        }
        return base;
    }

    /** 详情类端点：video_detail / multi_video_detail（含 /preload/ 变体）。 */
    private static boolean isDetailEndpointUrl(String url) {
        return url != null && (url.contains("/video_detail/") || url.contains("/multi_video_detail/"));
    }

    /**
     * 详情类端点的请求体：<b>单数</b> {@code series_id}（字符串）+ {@code content_type}。
     * 实测 content_type 可省；带上与官方抓包一致（multi_video_detail 抓包体里有 1004）。
     */
    private static JSONObject detailRequestJson(String seriesId) throws Exception {
        JSONObject body = new JSONObject();
        body.put("series_id", seriesId);
        body.put("content_type", 1004);
        return body;
    }


    /** 详情页「同系列剧集」逐季探测的并发度（一个季号一个请求，并行发出）。 */
    private static final int DETAIL_SEASON_PARALLEL = 6;

    /** 详情页逐季探测每批探几个季号（整批并行）。 */
    private static final int DETAIL_SEASON_BATCH = 6;

    /** 向「已见最大季」之上继续探时最多探几批；整批 0 命中即提前收工。 */
    private static final int DETAIL_SEASON_MAX_BATCH = 2;

    /** 向下补齐时最多回看多少个季号（防脏数据里季号过大导致请求爆炸）。 */
    private static final int DETAIL_SEASON_LOOKBACK = 12;

    /** 单个季号探测的等待上限（s），仅兜底防线程卡死。 */
    private static final long DETAIL_SEASON_PROBE_TIMEOUT_S = 20L;

    /** 合理的最大季/部数（超出视为脏数据）。 */
    private static final int SEARCH_SEASON_MAX = 200;

    /** 同系列季表缓存有效期：剧集更新极慢（不可能一天多出一季），24h 足够。 */
    private static final long SEASON_CACHE_TTL_MS = 24L * 60 * 60 * 1000;

    /** 季缓存最多保留多少个系列（LRU，内存与落盘同源）。 */
    private static final int SEASON_CACHE_MAX = 200;

    /** 季缓存落盘文件名（位于 {@link #setCacheDir} 注入的目录）。 */
    private static final String SEASON_CACHE_FILE = "season_cache.json";

    /**
     * 季数后缀识别：第N季 / 第N部（支持阿拉伯数字与中文数字），且必须位于片名末尾。
     * 末尾锚点是必要的——否则「离婚第二季特辑」这类特别篇会被误并入「离婚」系列，
     * 补季时污染结果。参考真果鉴用 {@code [\p{P}\s]*$}，这里用 {@code \s*$}
     * （parseSeason 已先 trim，尾部标点由 base 清理逻辑处理）。
     */
    private static final Pattern SEASON_MARK = Pattern.compile(
            "第\\s*([0-9０-９零〇一二两兩三四五六七八九十百]+)\\s*([季部])\\s*$");

    private final OkHttpClient client;

    /**
     * 网页版专用客户端：在 {@link #client} 基础上加整体调用超时。
     *
     * <p>榜单/搜索页只有 connect 8s + read 20s 的分段超时，`HTTP 200 + 0 字节`
     * 往往要等 read 超时才暴露，三次重试最坏可拖到 80s 以上——TV 用户看到的就是
     * 「一直在加载」。加 callTimeout 后单次封顶 12s，重试链整体可控。
     */
    private final OkHttpClient webClient;

    /**
     * 搜索专用客户端：在 {@link #webClient} 基础上把单次调用超时压到 5s。
     *
     * <p>网页路由页 CDN 挂起时 12s 也会被耗满，叠加多重试会把搜索拖到 ~50s；
     * 搜索对「网页页」的依赖只是补字段，短超时 + 放弃该路更划算。
     */
    private final OkHttpClient searchClient;

    /**
     * 播放器签名栈（x-gorgon/x-helios/x-medusa + branch-0 抖动）。
     * 与搜索/详情用的旧 X-Gorgon 是两套：播放接口 2026-10-14 起只认完整签名链。
     */
    private final PlaybackSigner playbackSigner = new PlaybackSigner();

    /* ==================== 取流归因汇总（HgReq / HgPlaySummary / HgEnv） ==================== */

    /**
     * 取流归因汇总开关。
     *
     * <p>true：每一轮取流 HTTP 只写一条 {@code HgReq ...} 键值行；进程启动写一条
     * {@code HgEnv ...}；一集播放结束写一条 {@code HgPlaySummary ...}。原来「每步一条」的
     * 请求/响应细节行（POST URL、HTTP len body、空 body 头、签名档位行）不再写。
     *
     * <p>false：完全回到改动前的日志（Hg* 一行不打，旧散行原样输出）。
     *
     * <p>字段里不含签名头内容、token、cookie、完整 URL：host 只留短标记 a/b/c…
     * （取值规则与示例见 docs/qa/32bit/applog-enrich.md）。
     */
    static final boolean HG_REQ_SUMMARY = true;

    /** 本集（一次播放会话）取流计数：以 HTTP 轮为单位，供 {@code HgPlaySummary} 汇总。 */
    private final AtomicInteger hgOkCount = new AtomicInteger();
    private final AtomicInteger hgEmptyCount = new AtomicInteger();
    private final AtomicInteger hgErrCount = new AtomicInteger();
    /** 本集最后一次实际生效的签名档位（metasec|builtin|none），播放结束时进总账。 */
    private volatile String hgSignerUsed = "-";

    /* ---- 播放模型缓存（首播加速，2026-11-03） ---- */

    /**
     * video_model 原始响应的进程内缓存有效期。
     *
     * <p>首播慢的根因是播放接口的「200 空 body 墙」：同一 vid 实测要空 6~24 次才拿到
     * 数据，叠加退避合计约 14 秒，且这段耗时与清晰度选择完全无关。详情页预热一次后
     * 播放页直接命中，起播只剩 fallback_api 一跳 + 下载重封装（TCL 真机实测重封装 2.2s）。
     * 取流地址带时效，不宜久留——5 分钟足够覆盖「进详情页 → 点播放」。
     */
    private static final long PLAY_MODEL_TTL_MS = 5L * 60 * 1000;

    /** 播放模型缓存条数（LRU）：详情页只预热首集与续播集，6 条够覆盖最近点开的几部剧。 */
    private static final int PLAY_MODEL_CACHE_MAX = 6;

    /** 播放模型缓存条目：原始 video_model JSON + 写入时刻。 */
    private static final class PlayModelEntry {
        final JSONObject model;
        final long at;

        PlayModelEntry(JSONObject model, long at) {
            this.model = model;
            this.at = at;
        }
    }

    /** 合并后的取流结果：把「是否被网关全拦」的判定一并带给所有等待方。 */
    private static final class PlayModelResult {
        final JSONObject model;
        final boolean blocked;

        PlayModelResult(JSONObject model, boolean blocked) {
            this.model = model;
            this.blocked = blocked;
        }
    }

    /** vid → 原始 video_model（LRU + {@link #PLAY_MODEL_TTL_MS}）。 */
    private final Map<String, PlayModelEntry> playModelCache =
            Collections.synchronizedMap(
                    new LinkedHashMap<String, PlayModelEntry>(8, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(Map.Entry<String, PlayModelEntry> eldest) {
                            return size() > PLAY_MODEL_CACHE_MAX;
                        }
                    });

    /**
     * 同 vid 取流请求合并表。
     *
     * <p>详情页预热与播放页起播可能同时请求同一集：两条链各打一遍 12~36 次空请求不仅
     * 白烧时间，还会以 60ms 间隔双倍轰击接口、自我放大风控。合并后只有一个在跑，
     * 另一条直接等结果（顺带共享「被网关全拦」的判定）。
     */
    private final Map<String, FutureTask<PlayModelResult>> playModelInflight = new HashMap<>();

    /**
     * BUG-104：原字段 {@code appChannelBlockedByGateway} 已移除，改为每次取流的
     * 局部标记（见 {@link #videoModel}）。NetClient 是全局单例，实例字段会被并发
     * 取流（起播 + 预取下一集）互相覆盖，导致「身份问题 / 该集未开放」文案张冠李戴。
     */

    public NetClient(OkHttpClient client) {
        this.client = client;
        this.webClient = client.newBuilder()
                .callTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
                .build();
        this.searchClient = client.newBuilder()
                .callTimeout(SEARCH_CALL_TIMEOUT_S, TimeUnit.SECONDS)
                .build();
        AppLog.INSTANCE.setInterfaceInfo(SignedRequest.BASE_URL,
                SignedRequest.deviceId(), SignedRequest.iid());
    }

    /** 榜单缓存条目：最后一次成功的分页结果。 */
    private static final class CachedRanking {
        final RankingPage page;
        final long at;

        CachedRanking(RankingPage page, long at) {
            this.page = page;
            this.at = at;
        }
    }

    /**
     * 榜单内存缓存（boardId#page → 最近一次成功结果，LRU + 24h）。
     *
     * <p>用途：所有重试都失败时返回「上一次成功抓到的同一页」，用户看到的是稍旧的
     * 榜单而不是白屏 + 错误文案。进程重启即失效，不落盘（榜单时效性强，不值得）。
     */
    private static final Map<String, CachedRanking> RANK_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<String, CachedRanking>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedRanking> eldest) {
                    return size() > RANK_CACHE_MAX;
                }
            });

    /** 同系列季表缓存条目：完整季表（含当前季）+ 写入时刻。 */
    private static final class CachedSeasons {
        final long at;
        final Map<Integer, Drama> seasons;

        CachedSeasons(long at, Map<Integer, Drama> seasons) {
            this.at = at;
            this.seasons = seasons;
        }
    }

    /**
     * 同系列季表缓存（{@code baseKey#unit} → 完整季表，LRU + 24h + 跨启动落盘）。
     *
     * <p>为什么值得缓存：用户反馈详情页「同系列剧集」加载太长。剧集更新极慢
     * （不可能一天多出一季），同一系列的季表 24h 内几乎不变；而详情页对同一部剧
     * 会被反复进入（返回再进、跨季跳转 S1→S3），每次都重跑「建议接口 + 全库搜索 +
     * 逐季探测」纯属浪费。命中后 &lt;1ms 返回，冷启动也能从落盘文件恢复。
     */
    private static final Map<String, CachedSeasons> SEASON_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<String, CachedSeasons>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedSeasons> eldest) {
                    return size() > SEASON_CACHE_MAX;
                }
            });

    /** 季缓存落盘文件；未注入（无 Context）时退化为纯内存缓存。 */
    private volatile File seasonCacheFile;

    /** 注入季缓存落盘目录并恢复历史季表（App 启动时调用一次）。 */
    /**
     * 启动时预热身份池：注册备用身份并让它慢慢「养熟」。
     *
     * <p>2026-12-04 起服务端对新注册身份一律回 200 空 body，只有注册了一段时间的
     * 身份才可能放行。备用身份必须在取流成功之外也要补，否则一次全空就再也
     * 没有可用的替代身份（[com.houg.tv.sign.DeviceRegister#switchToAgedBackup]）。
     */
    public void warmIdentityPool() {
        try {
            DeviceRegister.maybeRefillBackupsAsync(client);
        } catch (Throwable t) {
            AppLog.INSTANCE.e(TAG, "预热身份池失败（忽略）", t);
        }
    }

    public void setCacheDir(File dir) {
        if (dir == null) return;
        try {
            if (!dir.exists() && !dir.mkdirs()) return;
            seasonCacheFile = new File(dir, SEASON_CACHE_FILE);
            loadSeasonCache();
        } catch (Exception e) {
            AppLog.INSTANCE.d(TAG, "季缓存初始化失败 " + e.getMessage());
        }
    }

    /** 从磁盘恢复季表缓存（过期条目直接丢弃）。IO 线程。 */
    private void loadSeasonCache() {
        File f = seasonCacheFile;
        if (f == null || !f.exists()) return;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) buf.write(b, 0, n);
            JSONObject root = new JSONObject(new JSONTokener(buf.toString("UTF-8")));
            JSONArray list = root.optJSONArray("list");
            if (list == null) return;
            for (int i = 0; i < list.length(); i++) {
                JSONObject e = list.optJSONObject(i);
                if (e == null) continue;
                String key = e.optString("key", "");
                long at = e.optLong("at", 0L);
                if (key.isEmpty() || at <= 0
                        || System.currentTimeMillis() - at > SEASON_CACHE_TTL_MS) continue;
                JSONArray items = e.optJSONArray("items");
                if (items == null) continue;
                Map<Integer, Drama> seasons = new TreeMap<>();
                for (int j = 0; j < items.length(); j++) {
                    JSONObject o = items.optJSONObject(j);
                    if (o == null) continue;
                    String id = o.optString("id", "");
                    int s = o.optInt("s", 0);
                    if (id.isEmpty() || !isNumericId(id) || s <= 0 || s > SEARCH_SEASON_MAX) continue;
                    seasons.put(s, Drama.minimal(id, o.optString("t", ""), o.optString("c", "")));
                }
                if (!seasons.isEmpty()) SEASON_CACHE.put(key, new CachedSeasons(at, seasons));
            }
            AppLog.INSTANCE.d(TAG, "季缓存已恢复 " + SEASON_CACHE.size() + " 个系列");
        } catch (Exception e) {
            AppLog.INSTANCE.d(TAG, "季缓存读取失败 " + e.getMessage());
        }
    }

    /**
     * 季表整写入缓存并落盘。文件很小（≤200 个系列 × 每系几条 id/标题/封面），
     * 每次新增条目整写一次；tmp + rename 防写一半损坏。IO 线程。
     */
    private void rememberSeasons(String cacheKey, Map<Integer, Drama> seasons) {
        SEASON_CACHE.put(cacheKey,
                new CachedSeasons(System.currentTimeMillis(), new TreeMap<>(seasons)));
        saveSeasonCache();
    }

    private void saveSeasonCache() {
        File f = seasonCacheFile;
        if (f == null) return;
        try {
            // synchronizedMap 的迭代必须持锁（JDK 约定）
            List<Map.Entry<String, CachedSeasons>> snap;
            synchronized (SEASON_CACHE) {
                snap = new ArrayList<>(SEASON_CACHE.entrySet());
            }
            JSONArray list = new JSONArray();
            for (Map.Entry<String, CachedSeasons> e : snap) {
                CachedSeasons c = e.getValue();
                JSONArray items = new JSONArray();
                for (Map.Entry<Integer, Drama> s : c.seasons.entrySet()) {
                    JSONObject o = new JSONObject();
                    o.put("s", s.getKey().intValue());
                    o.put("id", s.getValue().id == null ? "" : s.getValue().id);
                    o.put("t", s.getValue().title == null ? "" : s.getValue().title);
                    o.put("c", s.getValue().cover == null ? "" : s.getValue().cover);
                    items.put(o);
                }
                JSONObject eo = new JSONObject();
                eo.put("key", e.getKey());
                eo.put("at", c.at);
                eo.put("items", items);
                list.put(eo);
            }
            JSONObject root = new JSONObject();
            root.put("v", 1);
            root.put("list", list);
            byte[] data = root.toString().getBytes("UTF-8");
            File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(data);
            }
            if (f.exists()) f.delete();
            if (!tmp.renameTo(f)) tmp.delete();
        } catch (Exception e) {
            AppLog.INSTANCE.d(TAG, "季缓存写入失败 " + e.getMessage());
        }
    }

    /* ==================== 数据模型 ==================== */

    public static final class Drama {
        public final String id;          // series_id
        public final String title;
        public final String cover;
        public final String intro;
        public final String episodeCount;
        public final String remark;      // 更新状态/共N集
        public final List<String> tags;

        Drama(String id, String title, String cover, String intro,
              String episodeCount, String remark, List<String> tags) {
            this.id = id;
            this.title = title;
            this.cover = cover;
            this.intro = intro;
            this.episodeCount = episodeCount;
            this.remark = remark;
            this.tags = tags;
        }

        /** 公开工厂方法：本地片名索引命中时构造精简 Drama（无简介/标签）。 */
        public static Drama minimal(String id, String title, String cover) {
            return new Drama(id, title, cover, "", "", "", Collections.<String>emptyList());
        }

        /** 带副标题（如「看到第 3 集」）的轻量卡片。 */
        public static Drama minimalWithRemark(String id, String title, String cover, String remark) {
            return new Drama(id, title, cover, "", "", remark, Collections.<String>emptyList());
        }
    }

    public static final class Episode {
        public final String vid;         // 每集视频 ID
        public final int index;          // 集号，从 1 开始
        public final String title;

        Episode(String vid, int index, String title) {
            this.vid = vid;
            this.index = index;
            this.title = title;
        }
    }

    public static final class SeriesDetail {
        public final String seriesId;
        public final String title;
        public final String cover;
        public final String intro;
        public final List<Episode> episodes;

        SeriesDetail(String seriesId, String title, String cover,
                     String intro, List<Episode> episodes) {
            this.seriesId = seriesId;
            this.title = title;
            this.cover = cover;
            this.intro = intro;
            this.episodes = episodes;
        }
    }

    public static final class Variant {
        public final String codec;        // codec_type（bytevc1=HEVC/H.265，h264=AVC/H.264）
        /** 清晰度**短边**（「1080P / 720P」的 P 语义）。竖屏短剧的原始下发值是长边，已折算。 */
        public final int height;
        /** 服务端原始下发的高度（竖屏短剧里是长边，如 1080x1924 下发 1924），仅用于日志。 */
        public final int rawHeight;
        public final List<String> urls;   // 该变体的多地址（已去重+解码）
        public final byte[] cencKey;      // CENC-AES-128 密钥（未加密时为 null）
        public final boolean encrypted;   // 是否 CENC 加密

        Variant(String codec, int height, int rawHeight, List<String> urls,
                byte[] cencKey, boolean encrypted) {
            this.codec = codec;
            this.height = height;
            this.rawHeight = rawHeight;
            this.urls = urls;
            this.cencKey = cencKey;
            this.encrypted = encrypted;
        }
    }

    /**
     * 把服务端下发的高度折算成「短边」（1080P 的 P 语义）。
     *
     * 线上日志 n7ojgxmyn7（TCL tc8000 / Android 11 / 2.0.10）：竖屏短剧下发
     * 1924/1282/962/854/642 五档，实际画面是 1080x1924——height 是**长边**。
     * 直接拿它跟「720P 上限」比较，1282(=720P) 会被判超限，只剩 642 可选，
     * 用户看到「调到 1080P 也没用、还是 600 多 P」。取 width 求短边即可对齐；
     * 服务端没给 width 时退回原值（保持旧行为，不猜测）。
     */
    private static int qualityShortSide(JSONObject holder, int q) {
        int w = parseDoubleInt(holder.opt("width"));
        if (w <= 0) w = parseDoubleInt(holder.opt("vwidth"));
        if (w > 0 && q > 0) return Math.min(w, q);
        return q;
    }

    /** 日志用：短边与原始值不同时写成「1924→1080」。 */
    private static String qualityDesc(int raw, int side) {
        return side > 0 && side != raw ? raw + "→" + side : String.valueOf(raw);
    }

    /**
     * 变体选择：优先 H.264，同编码内按高度降序。
     *
     * 背景（线上日志 DWIN-380P / 华为 Android 12）：HG同时下发 h264 与 bytevc1(HEVC)
     * 变体，旧逻辑一律按高度选，1080p 那档往往是 HEVC——而部分电视 SoC（尤其
     * 全志/晨星老方案与部分华为定制机）**根本没有 HEVC 硬解**，MediaCodec 初始化
     * 失败即黑屏无提示。故：
     *  - 设备不支持 HEVC 时（[deviceSupportsHevc] = false）：完全排除 HEVC 变体，
     *    只在 H.264 里选，宁可降清晰度也要能播；
     *  - 设备支持 HEVC 时：保持原策略（HEVC 效率更高、同清晰度码率更低），
     *    但 H.264 与 HEVC 同高度时优先 H.264——兼容性优先，避免软解兜底翻车。
     * H.264 缺失时仍返回 HEVC，不做强制丢弃（否则老片源可能无源可播）。
     */
    private static void sortVariantsForDevice(List<Variant> variants, boolean allowUnsupported) {
        // 用户显式选档（非「自动」）时允许试 HEVC：ROM 谎报/查询失败会把 1080P 电视
        // 误判成「无 HEVC」，只留 H.264 的 360 档，用户看到的就是「锁 360、手动切没用」。
        // 运行期真正解失败过（hevcVetoed）则不再放行，避免反复黑屏。
        final boolean persistedVeto = HevcVeto.shouldAvoidHevc(null);
        if (persistedVeto && !hevcVetoed) {
            AppLog.INSTANCE.d(TAG, "HgHevcVeto action=filter persisted=1 剔除 HEVC 变体");
        }
        final boolean hevcOk = hevcAcceptable(allowUnsupported) && !persistedVeto;
        boolean ascending = false;
        if (!hevcOk) {
            List<Variant> avcOnly = new ArrayList<>();
            for (Variant v : variants) {
                if (!isHevc(v.codec)) avcOnly.add(v);
            }
            if (!avcOnly.isEmpty()) {
                AppLog.INSTANCE.d(TAG, "【检验环节1】设备无 HEVC 硬解，剔除 "
                        + (variants.size() - avcOnly.size()) + " 个 HEVC/bytevc1 变体，"
                        + "只保留 H.264（剩余档位见下条选中日志）");
                variants.clear();
                variants.addAll(avcOnly);
            } else if (!variants.isEmpty()) {
                // 全部档位都是 HEVC、设备又没有硬解：丢掉就无源可播，只能留。
                // 此时必须改选**最低档**（升序）——按原策略选最高档等于让软解
                // 硬扛 1080p HEVC，线上实测直接 OutOfMemoryError。
                ascending = true;
                AppLog.INSTANCE.d(TAG, "【检验环节1】设备无 HEVC 硬解且全部档位都是 HEVC，"
                        + "改为按清晰度升序选最低档（避免软解高码率 HEVC 打爆内存）");
            }
        }
        final boolean asc = ascending;
        Collections.sort(variants, new Comparator<Variant>() {
            @Override
            public int compare(Variant a, Variant b) {
                if (a.height != b.height) {
                    if (asc) {
                        // 高度未知（0）视为最差，排在最后，避免被当成「最低档」选中
                        int ha = a.height > 0 ? a.height : Integer.MAX_VALUE;
                        int hb = b.height > 0 ? b.height : Integer.MAX_VALUE;
                        return ha < hb ? -1 : (ha > hb ? 1 : 0);
                    }
                    return b.height - a.height;
                }
                // 同高度：H.264 → HEVC → AV1（AV1 只在设备有硬解时才会留在列表里）
                return codecRank(a.codec) - codecRank(b.codec);
            }
        });
    }

    /** 同清晰度下的编码优先级：H.264(0) 兼容性最好 → HEVC(1) → AV1(2)。 */
    private static int codecRank(String codec) {
        String c = codec == null ? "" : codec.toLowerCase();
        if (c.contains("bytevc2") || c.contains("bvc2")) return 2;
        if (isHevc(c)) return 1;
        return 0;
    }

    /** codec_type 是否为 HEVC：bytevc1（HG传统写法）/ h265（codec_type=1 的写法）。 */
    private static boolean isHevc(String codec) {
        if (codec == null) return false;
        String c = codec.toLowerCase();
        return c.contains("bytevc1") || c.contains("h265") || c.contains("hevc")
                || c.contains("hvc1");
    }

    /**
     * 设备是否具备 HEVC(H.265) 硬解能力（结果缓存，探测只在首次调用做一次）。
     *
     * 用 MediaCodecList 查 `video/hevc` 的**硬件**解码器：有的 ROM 会挂软解
     * （名含 google/software），软解 1080p HEVC 在电视 SoC 上必然卡死，
     * 不能算「支持」。什么都不信时保守返回 false（走 H.264 更安全）。
     */
    private static Boolean hevcSupportedCache = null;

    /**
     * 运行期 HEVC 否决（真正解不出来时置位）。与 {@link #hevcSupportedCache} 区分：
     * 探测为 false 可能是 ROM 谎报/查询失败，用户显式选高清晰度时允许再试；
     * 一旦运行期真的解码失败过，就不再让他试（避免反复黑屏）。
     */
    private static volatile boolean hevcVetoed = false;

    /**
     * 运行期否决 HEVC：播放器实测「解码器初始化/解码失败」后调用。
     *
     * <p>为什么需要它：ROM 常谎报能力——{@link #deviceSupportsHevc} 是按
     * MediaCodecList 里有 `video/hevc` 硬件解码器来判定的，但「解码器存在」不等于
     * 「能解这个码流」。线上 DWIN-380P（华为 Android 12）：探测为 true，取流选中
     * bytevc1 1080p，然后硬解 INIT_FAILED → 切软解 → 软解同样失败 → 无限重建。
     *
     * <p>否决后本进程内所有后续取流都只挑 H.264，从源头避免再踩同一个坑。
     * 自 2026-12 起这次失败还会计入 {@link HevcVeto}：同一设备累计
     * {@link HevcVeto#HEVC_VETO_FAIL_THRESHOLD} 次后落盘，进程重启后仍只挑 H.264
     * （TTL 7 天，用户在播放器里切回硬解可清除）。旧实现只改内存，冷启动即重置，
     * 32 位/低内存/partial HEVC 机型因此反复被同一个码流卡死。
     */
    public static synchronized void disableHevc() {
        disableHevc(null, "runtime_veto");
    }

    /**
     * 运行期否决 HEVC，并把本次失败计入持久化否决（见 {@link HevcVeto}）。
     *
     * @param context 用于落盘；传 null 时用 HevcVeto 内部 attach 过的 Application
     * @param reason  失败原因，写日志与 prefs，便于线上判断是哪类失败
     */
    public static synchronized void disableHevc(android.content.Context context, String reason) {
        String why = reason == null || reason.trim().isEmpty() ? "runtime_veto" : reason.trim();
        hevcVetoed = true;
        if (hevcSupportedCache == null || hevcSupportedCache) {
            hevcSupportedCache = false;
            AppLog.INSTANCE.d(TAG, "运行期否决 HEVC：后续取流只选 H.264 reason=" + why);
        }
        HevcVeto.noteFailure(context, why);
    }

    private static synchronized boolean deviceSupportsHevc() {
        if (hevcSupportedCache != null) return hevcSupportedCache;
        boolean ok = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
            try {
                for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS)
                        .getCodecInfos()) {
                    if (info.isEncoder()) continue;
                    String name = info.getName().toLowerCase();
                    if (name.contains("google") || name.contains("software")
                            || name.contains("sw.") || name.contains("ffmpeg")) {
                        continue; // 软解，不计入
                    }
                    for (String type : info.getSupportedTypes()) {
                        if ("video/hevc".equalsIgnoreCase(type)) {
                            ok = true;
                            break;
                        }
                    }
                    if (ok) break;
                }
            } catch (Throwable t) {
                ok = false;
            }
        }
        AppLog.INSTANCE.d(TAG, "设备 HEVC 硬解能力=" + ok);
        hevcSupportedCache = ok;
        return ok;
    }

    public static final class VideoModel {
        public final String videoId;        // 请求的 vid
        public final List<String> urls;     // 最优变体的多地址（向后兼容）
        public final int duration;          // 秒
        public final String referer;        // App 版媒体固定 https://novel.snssdk.com/
        public final byte[] cencKey;        // 最优变体的 CENC-AES-128 密钥（未加密时为 null）
        public final boolean encrypted;     // 最优变体是否 CENC 加密
        public final List<Variant> variants; // 全部可选变体（按高度降序）
        /** 服务端本集下发的全部可播档位短边（设备编码过滤之前），供清晰度菜单展示与手动切档。 */
        public final java.util.Set<Integer> allHeights;
        public final String codec;          // 最优变体 codec
        public final int height;            // 最优变体高度

        VideoModel(String videoId, List<String> urls, int duration, String referer,
                   byte[] cencKey, boolean encrypted,
                   List<Variant> variants, java.util.Set<Integer> allHeights,
                   String codec, int height) {
            this.videoId = videoId;
            this.urls = urls;
            this.duration = duration;
            this.referer = referer;
            this.cencKey = cencKey;
            this.encrypted = encrypted;
            this.variants = variants;
            this.allHeights = allHeights;
            this.codec = codec;
            this.height = height;
        }
    }

    public static final class CatalogPage {
        public final List<Drama> dramas;
        public final boolean hasMore;
        public final int nextOffset;
        public final String sessionId;
        /** 筛选行（仅首次请求 need_selector_panel=true 时有值，翻页时为空） */
        public final List<FilterRow> filterRows;

        CatalogPage(List<Drama> dramas, boolean hasMore, int nextOffset, String sessionId) {
            this(dramas, hasMore, nextOffset, sessionId, new ArrayList<FilterRow>());
        }

        CatalogPage(List<Drama> dramas, boolean hasMore, int nextOffset, String sessionId,
                    List<FilterRow> filterRows) {
            this.dramas = dramas;
            this.hasMore = hasMore;
            this.nextOffset = nextOffset;
            this.sessionId = sessionId;
            this.filterRows = filterRows;
        }
    }

    /** 一个筛选胶囊（id 为空串表示「全部」，由 UI 自行插入）。 */
    public static final class FilterOption {
        public final String id;
        public final String label;

        FilterOption(String id, String label) {
            this.id = id;
            this.label = label;
        }
    }

    /** 一行筛选：类型（对应 select_items 的 key）+ 展示名 + 可选项。 */
    public static final class FilterRow {
        public final String type;
        public final String label;
        public final List<FilterOption> options;

        FilterRow(String type, String label, List<FilterOption> options) {
            this.type = type;
            this.label = label;
            this.options = options;
        }
    }

    public static final class DanmakuItem {
        public final String id;
        public final String text;
        public final long timeMs;

        DanmakuItem(String id, String text, long timeMs) {
            this.id = id;
            this.text = text;
            this.timeMs = timeMs;
        }
    }

    /** 榜单一条：名次 + 剧集 + 热度/评分等展示文案。 */
    public static final class RankItem {
        public final int rank;
        public final Drama drama;
        /** 热度文案，如「7850万热度」 */
        public final String heat;
        /** 评分文案，如「9.0」 */
        public final String score;
        /** 收藏文案，如「268.7万收藏」 */
        public final String favorite;
        /** 点赞文案，如「470.6万点赞」 */
        public final String like;
        /** 状态标签，如「新剧」「热播中」 */
        public final List<String> statusTags;

        RankItem(int rank, Drama drama, String heat, String score, String favorite, String like,
                 List<String> statusTags) {
            this.rank = rank;
            this.drama = drama;
            this.heat = heat;
            this.score = score;
            this.favorite = favorite;
            this.like = like;
            this.statusTags = statusTags;
        }
    }

    /** 榜单分页结果。 */
    public static final class RankingPage {
        public final String boardId;
        public final int page;
        public final int totalPages;
        public final boolean hasMore;
        /** 榜单更新时间文案，如「10月14日已更新 · 基于HG内观看/互动等综合热度排序」 */
        public final String updatedText;
        public final List<RankItem> items;

        RankingPage(String boardId, int page, int totalPages, boolean hasMore,
                    String updatedText, List<RankItem> items) {
            this.boardId = boardId;
            this.page = page;
            this.totalPages = totalPages;
            this.hasMore = hasMore;
            this.updatedText = updatedText;
            this.items = items;
        }
    }

    /**
     * 榜单定义。{@code boardId} 是我们自己的稳定标识（也用于 UI 记忆选中项）；
     * {@code path} 是HG网页 {@code /rank/&lt;path&gt;} 的路径段。
     */
    public static final class RankBoard {
        public final String boardId;
        public final String path;
        public final String label;

        public RankBoard(String boardId, String path, String label) {
            this.boardId = boardId;
            this.path = path;
            this.label = label;
        }
    }

    /** 可用榜单列表（顺序即 UI 展示顺序）。 */
    public static final List<RankBoard> RANK_BOARDS = Collections.unmodifiableList(
            new ArrayList<RankBoard>() {{
                add(new RankBoard("hot-drama", "hot-drama", "热播榜"));
                add(new RankBoard("hot-real-drama", "hot-real-drama", "真人剧榜"));
                add(new RankBoard("hot-comic-drama", "hot-comic-drama", "漫剧榜"));
                add(new RankBoard("hot-ai-drama", "hot-ai-drama", "AI剧榜"));
            }});

    /* ==================== 分类（App 版） ==================== */

    public CatalogPage catalog(String genreKey, String scene, int offset, String sessionId) throws Exception {
        AppLog.INSTANCE.d(TAG, "catalog genre=" + genreKey + " scene=" + scene + " offset=" + offset);
        // HG优先：App 版分类（X-Argus 签名族）→ 网页版公开分类页（免签名免 Cookie，
        // 与 HGTV 同款路径 /category/<real|comic|ai>-drama）。
        try {
            CatalogPage p = appCatalog(genreKey, scene, offset, sessionId);
            if (!p.dramas.isEmpty()) {
                return p;
            }
            if (!p.hasMore) {
                // 尾页：App 接口明确 has_more=false 且本页为空 → 正常结束。
                // 不能再回退网页版：网页版分页总数少于 App（ai-drama 只有 40 多页），
                // 同一 offset 换算出的 page 常常 404，会把整个分类判为失败。
                AppLog.INSTANCE.d(TAG, "【栏目】App 分类到尾页（has_more=false），直接结束");
                return p;
            }
            AppLog.INSTANCE.d(TAG, "【栏目】App 分类为空，回退网页版 category");
        } catch (Exception e) {
            AppLog.INSTANCE.e(TAG, "【栏目】App 分类失败，回退网页版 category", e);
        }
        try {
            CatalogPage w = webCatalog(genreKey, offset);
            if (!w.dramas.isEmpty()) {
                return w;
            }
            AppLog.INSTANCE.d(TAG, "【栏目】网页版也为空");
        } catch (Exception e) {
            AppLog.INSTANCE.e(TAG, "【栏目】网页版也失败", e);
        }
        throw new Exception("栏目暂无数据");
    }

    /**
     * 推荐流（导航栏「推荐」页数据源）。
     *
     * <p>HG 没有独立的推荐 endpoint —— 分类 landpage 接口里的 {@code sort} 维度就是它
     * （分类页筛选行第三项「推荐」，见 {@link #FILTER_ROW_DEFS}）。这里用
     * {@code sort=hot_score}（服务端默认推荐排序）+ 三个大类混合，得到全站推荐流。
     * 响应结构与目录页完全相同，直接复用 {@link #parseDrama}。
     */
    public CatalogPage recommend(int offset, String sessionId) throws Exception {
        return recommend(offset, sessionId, "");
    }

    /**
     * 推荐流（可指定类型偏好）。
     *
     * @param genreKey 空串/"all" = 三大类混合；否则只取该大类
     *                 （short_play 真人剧 / comic_series 漫剧 / ai_series AI剧）。
     *                 设置页「刷短剧偏好」即写在这里，用于让推荐流偏向用户口味。
     */
    public CatalogPage recommend(int offset, String sessionId, String genreKey) throws Exception {
        JSONArray genres = new JSONArray();
        boolean single = genreKey != null && !genreKey.isEmpty() && !"all".equals(genreKey);
        if (single) {
            genres.put(genreKey);
        } else {
            genres.put("short_play");
            genres.put("comic_series");
            genres.put("ai_series");
        }
        AppLog.INSTANCE.d(TAG, "recommend 推荐流 offset=" + offset
                + " genre=" + (single ? genreKey : "三大类混合") + " sort=hot_score");
        return landpage(genres, "hot_score", "default", offset, sessionId);
    }

    /** App 版分类（catalog 的签名 POST 主体）。 */
    private CatalogPage appCatalog(String genreKey, String scene, int offset, String sessionId) throws Exception {
        return landpage(new JSONArray().put(genreKey), "online_time", scene, offset, sessionId);
    }

    /**
     * 分类 landpage 的公共 POST 主体：目录页（sort=online_time）与推荐流（sort=hot_score）共用。
     * 抽出来是为了让「推荐」不必复制一份 40 行的取数/解析逻辑。
     */
    private CatalogPage landpage(JSONArray genreArr, String sort, String scene,
                                 int offset, String sessionId) throws Exception {
        JSONObject selectItems = new JSONObject();
        selectItems.put("genre", genreArr);
        selectItems.put("sort", new JSONArray().put(sort));
        selectItems.put("gender", new JSONArray());
        selectItems.put("category_dim_theme", new JSONArray());
        selectItems.put("category_dim_role", new JSONArray());
        selectItems.put("category_dim_epoch", new JSONArray());
        selectItems.put("online_time", new JSONArray());
        selectItems.put("creation_status", new JSONArray());

        JSONObject body = new JSONObject();
        body.put("req_scene", scene == null ? "" : scene);
        body.put("offset", offset);
        body.put("limit", 18);
        body.put("req_type", "only_content");
        body.put("need_selector_panel", false);
        body.put("client_req_type", offset > 0 ? 2 : 3);
        body.put("session_id", sessionId == null ? "" : sessionId);
        body.put("filter_ids", "");
        body.put("select_items", selectItems);

        JSONObject root = appPost("/reading/distribution/category/landpage/v/", body.toString());
        JSONObject data = root.optJSONObject("data");
        if (data == null) {
            throw new Exception("HG分类接口未返回数据");
        }
        JSONArray rows = data.optJSONArray("video_data");
        List<Drama> dramas = new ArrayList<>();
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                Drama d = parseDrama(row.optJSONObject("video_data"), row);
                if (d != null && d.id != null && !d.id.isEmpty()) {
                    dramas.add(d);
                }
            }
        }
        boolean hasMore = data.optBoolean("has_more", false);
        int nextOffset = data.optInt("next_offset", offset + (rows == null ? 0 : rows.length()));
        String nextSession = data.optString("session_id", sessionId == null ? "" : sessionId);
        AppLog.INSTANCE.d(TAG, "catalog 返回 " + dramas.size() + " 条 hasMore=" + hasMore);
        return new CatalogPage(dramas, hasMore, nextOffset, nextSession);
    }

    /* ==================== 分类页（带 6 维筛选） ==================== */

    /** 筛选行展示顺序：类型 + 中文名（与参考实现一致）。 */
    private static final String[][] FILTER_ROW_DEFS = {
            {"category_dim_theme", "主题"},
            {"category_dim_role", "设定"},
            {"category_dim_epoch", "背景"},
            {"sort", "推荐"},
            {"gender", "受众"},
            {"online_time", "时间"}
    };

    private static String filterRowLabel(String type) {
        for (String[] def : FILTER_ROW_DEFS) {
            if (def[0].equals(type)) return def[1];
        }
        return type;
    }

    private static boolean isFilterRowType(String type) {
        for (String[] def : FILTER_ROW_DEFS) {
            if (def[0].equals(type)) return true;
        }
        return false;
    }

    /**
     * 分类页数据（仅 App 接口，不走网页兜底：网页版不支持筛选，静默降级会让筛选看起来失效）。
     * {@code wantSelector=true} 时服务端会额外下发 {@code selector_rows}，用于渲染筛选胶囊。
     */
    public CatalogPage category(String genreKey, String scene, int offset, String sessionId,
                                Map<String, String> filters, boolean wantSelector) throws Exception {
        AppLog.INSTANCE.d(TAG, "category genre=" + genreKey + " scene=" + scene
                + " offset=" + offset + " filters=" + filters + " selector=" + wantSelector);
        JSONObject selectItems = new JSONObject();
        JSONArray genreArr = new JSONArray();
        if (genreKey != null && !genreKey.isEmpty()) genreArr.put(genreKey);
        selectItems.put("genre", genreArr);
        // 推荐为空时按热度排：服务端对空 sort 的容错未知，且「全部」在交互上等价于默认推荐
        String sort = filters == null ? null : filters.get("sort");
        selectItems.put("sort", new JSONArray().put(sort == null || sort.isEmpty() ? "hot_score" : sort));
        selectItems.put("gender", filterArray(filters, "gender"));
        selectItems.put("category_dim_theme", filterArray(filters, "category_dim_theme"));
        selectItems.put("category_dim_role", filterArray(filters, "category_dim_role"));
        selectItems.put("category_dim_epoch", filterArray(filters, "category_dim_epoch"));
        selectItems.put("online_time", filterArray(filters, "online_time"));
        selectItems.put("creation_status", new JSONArray());

        JSONObject body = new JSONObject();
        body.put("req_scene", scene == null ? "" : scene);
        body.put("offset", offset);
        body.put("limit", 18);
        body.put("req_type", wantSelector ? "default" : "only_content");
        body.put("need_selector_panel", wantSelector);
        body.put("client_req_type", wantSelector ? 3 : (offset > 0 ? 2 : 3));
        body.put("session_id", sessionId == null ? "" : sessionId);
        body.put("filter_ids", "");
        body.put("select_items", selectItems);

        JSONObject root = appPost("/reading/distribution/category/landpage/v/", body.toString());
        JSONObject data = root.optJSONObject("data");
        if (data == null) throw new Exception("HG分类接口未返回数据");

        JSONArray rows = data.optJSONArray("video_data");
        List<Drama> dramas = new ArrayList<>();
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                Drama d = parseDrama(row.optJSONObject("video_data"), row);
                if (d != null && d.id != null && !d.id.isEmpty()) dramas.add(d);
            }
        }
        boolean hasMore = data.optBoolean("has_more", false);
        int nextOffset = data.optInt("next_offset", offset + (rows == null ? 0 : rows.length()));
        String nextSession = data.optString("session_id", sessionId == null ? "" : sessionId);
        List<FilterRow> filterRows = wantSelector
                ? parseFilterRows(data.optJSONArray("selector_rows"))
                : new ArrayList<FilterRow>();
        AppLog.INSTANCE.d(TAG, "category 返回 " + dramas.size() + " 条 hasMore=" + hasMore
                + " 筛选项=" + filterRows.size() + " 行");
        return new CatalogPage(dramas, hasMore, nextOffset, nextSession, filterRows);
    }

    private static JSONArray filterArray(Map<String, String> filters, String key) {
        JSONArray arr = new JSONArray();
        if (filters == null) return arr;
        String value = filters.get(key);
        if (value != null && !value.isEmpty()) arr.put(value);
        return arr;
    }

    /** 解析 selector_rows：[{type, items:[{selector_item_id, show_name}]}] → 固定 6 行。 */
    private static List<FilterRow> parseFilterRows(JSONArray rows) {
        List<FilterRow> out = new ArrayList<>();
        Map<String, FilterRow> byType = new HashMap<>();
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                String type = optText(row, "type");
                if (!isFilterRowType(type)) continue;
                JSONArray items = row.optJSONArray("items");
                if (items == null) continue;
                List<FilterOption> options = new ArrayList<>();
                Set<String> seen = new HashSet<>();
                for (int j = 0; j < items.length(); j++) {
                    JSONObject item = items.optJSONObject(j);
                    if (item == null) continue;
                    String id = firstNonEmpty(optText(item, "selector_item_id"));
                    String label = firstNonEmpty(optText(item, "show_name"));
                    if (id.isEmpty() || label.isEmpty() || seen.contains(id)) continue;
                    seen.add(id);
                    options.add(new FilterOption(id, label));
                }
                if (!options.isEmpty()) byType.put(type, new FilterRow(type, filterRowLabel(type), options));
            }
        }
        // 固定顺序输出；排序/时间两行即使服务端没给也本地兜底（id 语义已确认）
        for (String[] def : FILTER_ROW_DEFS) {
            FilterRow row = byType.get(def[0]);
            if (row == null) row = fallbackFilterRow(def[0]);
            if (row != null) out.add(row);
        }
        return out;
    }

    /** 排序 / 时间两行的本地兜底（其余维度依赖服务端下发的 cate_* id，不伪造）。 */
    private static FilterRow fallbackFilterRow(String type) {
        List<FilterOption> options = new ArrayList<>();
        if ("sort".equals(type)) {
            options.add(new FilterOption("online_time", "最新上架"));
            options.add(new FilterOption("hot_score", "最高热度"));
            options.add(new FilterOption("hot_collect", "最高收藏"));
        } else if ("online_time".equals(type)) {
            options.add(new FilterOption("days_7", "7天内上新"));
            options.add(new FilterOption("days_14", "14天内上新"));
            options.add(new FilterOption("days_30", "30天内上新"));
            options.add(new FilterOption("days_90", "90天内上新"));
        } else {
            return null;
        }
        return new FilterRow(type, filterRowLabel(type), options);
    }

    /* ==================== 分类（网页版兜底） ==================== */

    /** 网页版分类每页条数（服务端固定 24）。 */
    private static final int WEB_CATEGORY_PAGE_SIZE = 24;

    /** 网页版分类最大页码（防御脏数据导致无限翻页）。 */
    private static final int WEB_CATEGORY_MAX_PAGE = 200;

    /** genre key → 网页版分类路径（与 HGTV 一致）。 */
    private static String webCategoryPath(String genreKey) {
        if ("comic_series".equals(genreKey)) return "comic-drama";
        if ("ai_series".equals(genreKey)) return "ai-drama";
        return "real-drama";
    }

    /**
     * 网页版分类：{@code GET /category/&lt;path&gt;[?page=N]}，免签名免 Cookie。
     * 列表内嵌在页面 {@code _ROUTER_DATA} 里：{@code loaderData} →
     * {@code category_$}（字面量 key）/ {@code category_page} →
     * {@code recommendList}（或 {@code categoryData.recommendList}），
     * {@code pagination.totalPages} 判断是否还有下一页。
     */
    public CatalogPage webCatalog(String genreKey, int offset) throws Exception {
        int page = offset / WEB_CATEGORY_PAGE_SIZE + 1;
        if (page < 1) page = 1;
        if (page > WEB_CATEGORY_MAX_PAGE) throw new Exception("栏目翻页超出上限");
        String url = EndpointConfig.INSTANCE.webBase() + "/category/" + webCategoryPath(genreKey)
                + (page > 1 ? "?page=" + page : "");
        AppLog.INSTANCE.d(TAG, "【栏目】网页版 genre=" + genreKey + " url=" + url);
        JSONObject root = fetchRouterData(url);
        JSONObject pageObj = findLoaderPage(root, "category_$", "category_page");
        if (pageObj == null) {
            throw new Exception("栏目页面结构异常");
        }
        JSONArray rows = pageObj.optJSONArray("recommendList");
        if (rows == null) {
            JSONObject categoryData = pageObj.optJSONObject("categoryData");
            if (categoryData != null) rows = categoryData.optJSONArray("recommendList");
        }
        List<Drama> dramas = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                Drama d = parseDrama(row.optJSONObject("video_data"), row);
                // 与 HGTV valid() 一致：id 必须是纯数字、标题非空、按 id 去重
                if (d == null || d.id == null || d.title == null || d.title.isEmpty()) continue;
                if (!d.id.matches("\\d{1,30}")) continue;
                if (!seen.add(d.id)) continue;
                dramas.add(d);
            }
        }
        JSONObject pagination = pageObj.optJSONObject("pagination");
        int totalPages = pagination == null ? page : pagination.optInt("totalPages", page);
        boolean hasMore = page < totalPages;
        AppLog.INSTANCE.d(TAG, "【栏目】网页版返回 " + dramas.size()
                + " 条 page=" + page + "/" + totalPages + " hasMore=" + hasMore);
        return new CatalogPage(dramas, hasMore, page * WEB_CATEGORY_PAGE_SIZE, "");
    }

    /**
     * 拉取某个分类的全量片单（翻页到底），用于构建本地片名索引。
     * @param maxPages 翻页上限（防御，避免接口异常导致无限拉取）
     */
    public List<Drama> catalogAll(String genreKey, String scene, int maxPages) throws Exception {
        List<Drama> all = new ArrayList<>();
        int offset = 0;
        String session = "";
        for (int page = 0; page < maxPages; page++) {
            CatalogPage p;
            try {
                p = catalog(genreKey, scene, offset, session);
            } catch (Exception e) {
                if (page == 0) throw e;
                // 中途某页失败：保留已拉到的数据。旧实现直接抛出 → 上层丢弃整个分类
                // （日志实测 ai_series 尾页 404 把 3412 条索引覆写成 0 条）。
                AppLog.INSTANCE.e(TAG, "catalogAll genre=" + genreKey + " 第" + (page + 1)
                        + "页失败，保留前 " + all.size() + " 条", e);
                break;
            }
            all.addAll(p.dramas);
            if (!p.hasMore || p.dramas.isEmpty()) break;
            offset = p.nextOffset;
            session = p.sessionId;
        }
        AppLog.INSTANCE.d(TAG, "catalogAll genre=" + genreKey + " 共 " + all.size() + " 条");
        return all;
    }

    /* ==================== 榜单（网页版） ==================== */

    /**
     * 拉取HG官方榜单一页：{@code GET /rank/&lt;board.path&gt;}（page&gt;1 时加
     * {@code ?page=N}）。页面是 SSR 直出的 HTML，榜单数据内嵌在
     * {@code data-fn-args} 脚本属性里（两种形态：双引号包裹的 mergeLoaderData、
     * 单引号包裹的 run-router-data-fn），解析出 {@code rankList} 数组。
     * 与搜索同站免签名，复用 {@link #getText(String)}。
     *
     * <p><b>解析级重试 + 缓存兜底</b>：{@link #getText(String)} 只保证拿到非空
     * HTML，实测仍有约 8% 的响应 200 + 空 body、或解析不出 rankList。这里把
     * 「抓取 + 解析 + 校验」整体重试 {@link #RANK_FETCH_ATTEMPTS} 轮；全部失败时
     * 返回同页最近一次成功的缓存结果（≤24h），把「白屏/错误页」变成「稍旧内容」。
     */
    public RankingPage ranking(RankBoard board, int page) throws Exception {
        if (board == null || page < 1 || page > RANK_MAX_PAGE) {
            throw new Exception("榜单页码无效");
        }
        Exception lastError = null;
        for (int attempt = 0; attempt < RANK_FETCH_ATTEMPTS; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(RANK_RETRY_BACKOFF_MS * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try {
                RankingPage p = fetchRanking(board, page);
                RANK_CACHE.put(board.boardId + "#" + page,
                        new CachedRanking(p, System.currentTimeMillis()));
                return p;
            } catch (Exception e) {
                lastError = e;
                AppLog.INSTANCE.e(TAG, "ranking 第" + (attempt + 1) + "轮失败 board="
                        + board.boardId + " page=" + page, e);
            }
        }
        // 缓存兜底：宁可给旧数据也不给白屏
        CachedRanking cached = RANK_CACHE.get(board.boardId + "#" + page);
        if (cached != null
                && System.currentTimeMillis() - cached.at <= RANK_CACHE_TTL_MS) {
            AppLog.INSTANCE.d(TAG, "ranking 使用缓存兜底 board=" + board.boardId
                    + " page=" + page + " age_ms=" + (System.currentTimeMillis() - cached.at));
            return cached.page;
        }
        throw lastError != null ? lastError : new Exception("榜单暂无数据");
    }

    /** 单次「抓取 + 解析 + 校验」，不含重试与缓存。 */
    private RankingPage fetchRanking(RankBoard board, int page) throws Exception {
        String url = EndpointConfig.INSTANCE.webBase() + "/rank/" + board.path + (page > 1 ? "?page=" + page : "");
        AppLog.INSTANCE.d(TAG, "ranking board=" + board.boardId + " page=" + page);
        List<RankItem> items;
        String html;
        JSONObject content;
        try {
            html = getText(url);
            if (html == null || html.isEmpty() || html.length() > 4 << 20) {
                throw new Exception("榜单页面无响应或过大");
            }
            content = extractRankContent(html);
            if (content == null || !content.optBoolean("isSuccess", false)) {
                throw new Exception("榜单数据不可用");
            }
            JSONArray rows = content.optJSONArray("rankList");
            items = new ArrayList<>();
            if (rows != null) {
                int previous = (page - 1) * RANK_PAGE_SIZE;
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row == null) continue;
                    RankItem item = parseRankRow(row, previous);
                    if (item != null) items.add(item);
                }
            }
        } catch (Exception e) {
            AppLog.INSTANCE.e(TAG, "ranking 失败 board=" + board.boardId, e);
            throw e;
        }
        if (items.isEmpty()) {
            throw new Exception("榜单暂无数据");
        }
        JSONObject pagination = content.optJSONObject("pagination");
        int pageNum = pagination == null ? page : pagination.optInt("pageNum", page);
        int totalPages = pagination == null ? page : pagination.optInt("totalPages", page);
        boolean hasMore = pageNum < totalPages && !isEmpty(pagination == null ? null : pagination.optString("nextUrl", ""));
        // updatedText 在 loaderData 的 rank_*/page 页对象里，脚本形态二没有；用页面级解析兜底
        String updatedText = extractRankUpdatedText(html);
        AppLog.INSTANCE.d(TAG, "ranking 返回 " + items.size() + " 条 page=" + pageNum + "/" + totalPages);
        return new RankingPage(board.boardId, pageNum, totalPages, hasMore, updatedText, items);
    }

    /**
     * 从 HTML 提取榜单数据对象（{@code isSuccess}/{@code rankList}/{@code pagination}）。
     * 两种脚本形态统一兼容：先扫单引号属性（形态二 JSON 直接在参数数组里），
     * 再扫双引号属性（形态二嵌套在 routerDataFnArgs[0] 字符串里）。
     */
    private static JSONObject extractRankContent(String html) {
        // 形态三（2026-11 起线上）：数据在 <script>_ROUTER_DATA = {...}</script> 的
        // loaderData["rank_<board>/page"].content 里；data-fn-args 只剩导航 key，
        // 旧解析因此返回 null → 榜单页一直「加载不出来」。
        JSONObject routed = extractRankFromRouterData(html);
        if (routed != null) return routed;
        // 形态二（单引号）：data-fn-args='[key, "content", {isSuccess, rankList...}]'
        Matcher sq = RANK_FN_ARGS_SQ.matcher(html);
        while (sq.find()) {
            Object arr = parseJsonLenient(unescapeHtml(sq.group(1)));
            if (!(arr instanceof JSONArray)) continue;
            JSONArray a = (JSONArray) arr;
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o != null && o.has("rankList")) return o;
            }
        }
        // 形态一（双引号）：mergeLoaderData 的 routerDataFnArgs[0] 是 JSON 字符串
        Matcher dq = RANK_FN_ARGS_DQ.matcher(html);
        while (dq.find()) {
            Object arr = parseJsonLenient(unescapeHtml(dq.group(1)));
            if (!(arr instanceof JSONArray)) continue;
            JSONArray a = (JSONArray) arr;
            for (int i = 0; i < a.length(); i++) {
                JSONObject entry = a.optJSONObject(i);
                if (entry == null) continue;
                JSONArray fnArgs = entry.optJSONArray("routerDataFnArgs");
                if (fnArgs == null || fnArgs.length() == 0) continue;
                Object v = parseJsonLenient(fnArgs.optString(0));
                if (v instanceof JSONObject && ((JSONObject) v).has("rankList")) {
                    return (JSONObject) v;
                }
            }
        }
        return null;
    }

    /**
     * 从 {@code _ROUTER_DATA = {...}} 对象字面量里取榜单 content。
     *
     * <p>站点结构：{@code loaderData["rank_<board>/page"].content}
     * 含 {@code isSuccess / rankList / pagination}，与旧形态的数据对象一致。
     */
    private static JSONObject extractRankFromRouterData(String html) {
        int idx = html.indexOf("_ROUTER_DATA");
        if (idx < 0) return null;
        int eq = html.indexOf('=', idx);
        if (eq < 0) return null;
        int start = -1;
        for (int i = eq + 1; i < html.length(); i++) {
            char c = html.charAt(i);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') continue;
            if (c == '{') start = i;
            break;
        }
        if (start < 0) return null;
        String json = balancedObject(html, start);
        if (json == null) return null;
        try {
            JSONObject root = new JSONObject(json);
            JSONObject loader = root.optJSONObject("loaderData");
            if (loader == null) return null;
            java.util.Iterator<String> keys = loader.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                if (k == null || !k.startsWith("rank_") || !k.endsWith("/page")) continue;
                JSONObject page = loader.optJSONObject(k);
                if (page == null) continue;
                JSONObject content = page.optJSONObject("content");
                if (content != null && content.has("rankList")) return content;
            }
        } catch (Throwable ignored) {
            // 结构再变就回落到旧的两种形态
        }
        return null;
    }

    /** 从 start（'{' 位置）截取括号配平的 JSON 对象；字符串内的括号/转义不计入。 */
    private static String balancedObject(String s, int start) {
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int i = start; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (esc) {
                    esc = false;
                } else if (c == '\\') {
                    esc = true;
                } else if (c == '"') {
                    inStr = false;
                }
                continue;
            }
            if (c == '"') {
                inStr = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) return s.substring(start, i + 1);
            }
        }
        return null;
    }

    /** 解析单条榜单行。rank 必须落在当前页区间且不重复出现倒退（防御脏数据）。 */
    private static RankItem parseRankRow(JSONObject row, int previousMax) {
        String id = firstNonEmpty(optText(row, "seriesId"), optText(row, "id"));
        if (id == null || id.isEmpty() || !id.matches("\\d{10,30}")) return null;
        String title = optText(row, "title");
        if (title == null || title.isEmpty()) return null;
        int rank = row.optInt("rank", 0);
        if (rank <= previousMax || rank > previousMax + RANK_PAGE_SIZE) return null;

        String cover = optText(row, "cover");
        String intro = optText(row, "description");
        String heat = optText(row, "heatText");
        String score = optText(row, "scoreText");
        if (score != null) score = score.replaceFirst("^评分", "");
        String favorite = optText(row, "favoriteText");
        String like = optText(row, "likeText");
        // 展示行：热度 + 状态标签（第1名另有金色徽标由 UI 处理）
        StringBuilder remark = new StringBuilder();
        if (heat != null && !heat.isEmpty()) remark.append(heat);
        List<String> statusTags = new ArrayList<>();
        JSONArray st = row.optJSONArray("statusTags");
        if (st != null) {
            for (int i = 0; i < st.length(); i++) {
                String t = st.optString(i);
                if (t != null && !t.isEmpty()) statusTags.add(t);
            }
        }
        List<String> tags = new ArrayList<>();
        JSONArray tg = row.optJSONArray("tags");
        if (tg != null) {
            for (int i = 0; i < tg.length(); i++) {
                addTag(tags, tg.optString(i));
            }
        }
        if (statusTags.size() > 0) {
            addTag(tags, statusTags.get(0));
        }
        Drama drama = new Drama(id, title, cover, intro, "", remark.toString(), tags);
        return new RankItem(rank, drama, heat, score, favorite, like, statusTags);
    }

    /** 从页面 JSON 里抠出 updatedText（形态二没有此字段，找不到就空串）。 */
    private static String extractRankUpdatedText(String html) {
        int i = html.indexOf("\"updatedText\"");
        if (i < 0) i = html.indexOf("updatedText");
        if (i < 0) return "";
        int colon = html.indexOf(':', i);
        if (colon < 0) return "";
        int q1 = html.indexOf('"', colon + 1);
        if (q1 < 0) return "";
        int q2 = html.indexOf('"', q1 + 1);
        if (q2 < 0) return "";
        String raw = html.substring(q1 + 1, q2);
        // 该字段在 _ROUTER_DATA 的 JSON 字符串里，中文是原样、斜杠可能被转义
        return unescapeHtml(raw).replace("\\u002F", "/");
    }

    /** HTML 实体反转义（仅处理 &quot; &amp; &lt; &gt; &#39; 与数字实体）。 */
    private static String unescapeHtml(String s) {
        if (s == null || s.indexOf('&') < 0) return s;
        return s.replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&amp;", "&");
    }

    /** 宽容 JSON 解析：用 JSONTokener 只取前缀合法值，失败返回 null。 */
    private static Object parseJsonLenient(String s) {
        if (s == null) return null;
        s = s.trim();
        if (s.isEmpty()) return null;
        try {
            JSONTokener t = new JSONTokener(s);
            Object v = t.nextValue();
            return v;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    /* ==================== 详情（App 版） ==================== */

    public SeriesDetail detail(String seriesId) throws Exception {
        AppLog.INSTANCE.d(TAG, "detail series_id=" + seriesId);
        // 先试 App 版详情（X-Argus 签名族，实测有数据）；失败/为空时回退网页版详情（返回完整 vid_list）。
        try {
            SeriesDetail d = appDetail(seriesId);
            if (!d.episodes.isEmpty()) {
                return d;
            }
            AppLog.INSTANCE.d(TAG, "App 详情为空，回退网页版详情");
        } catch (Exception e) {
            AppLog.INSTANCE.e(TAG, "App 详情失败，回退网页版详情", e);
        }
        try {
            SeriesDetail w = webDetail(seriesId);
            if (w.episodes.isEmpty()) {
                // 两路都拿不到剧集：该 series_id 在服务端无有效内容（已下架/无效条目）。
                // 抛明确异常，让详情页提示"可能已下架"，而不是让用户看到黑屏卡死。
                throw new Exception("该内容可能已下架或暂时无法观看");
            }
            return w;
        } catch (Exception e) {
            AppLog.INSTANCE.e(TAG, "detail 全部失败 series_id=" + seriesId, e);
            throw e;
        }
    }

    /** App 版详情：data.video_data.video_list[]（每项 vid + vid_index）。 */
    private SeriesDetail appDetail(String seriesId) throws Exception {
        JSONObject body = new JSONObject();
        body.put("series_id", seriesId);

        JSONObject root = appPost("/novel/player/video_detail/v1/", body.toString());
        JSONObject data = root.optJSONObject("data");
        if (data == null) data = new JSONObject();
        JSONObject vd = data.optJSONObject("video_data");
        if (vd == null || vd.length() == 0) vd = data;

        String title = firstNonEmpty(optText(vd, "series_title"), optText(vd, "series_name"),
                optText(vd, "title"), seriesId);
        String cover = firstNonEmpty(optText(vd, "series_cover"), optText(vd, "cover"));
        String intro = firstNonEmpty(optText(vd, "series_intro"), optText(vd, "video_desc"));

        List<Episode> episodes = new ArrayList<>();
        JSONArray list = vd.optJSONArray("video_list");
        if (list == null) list = data.optJSONArray("video_list");
        if (list != null) {
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) continue;
                String vid = item.optString("vid");
                int idx = item.optInt("vid_index", 0);
                if (vid.isEmpty() || idx < 1) continue;
                episodes.add(new Episode(vid, idx, "第" + idx + "集"));
            }
        }
        Collections.sort(episodes, new Comparator<Episode>() {
            @Override
            public int compare(Episode a, Episode b) {
                return a.index - b.index;
            }
        });
        AppLog.INSTANCE.d(TAG, "App detail 返回 " + episodes.size() + " 集");
        return new SeriesDetail(seriesId, title, cover, intro, episodes);
    }

    /** 网页版详情：seriesDetail.vid_list 字符串数组，集号按下标 + 1。 */
    private SeriesDetail webDetail(String seriesId) throws Exception {
        String url = EndpointConfig.INSTANCE.webBase() + "/detail?series_id=" + encode(seriesId);
        // 桌面 UA：网页端按 UA 分档发免费集配额（移动 UA 3 集 / 桌面 UA 5 集），
        // 用移动 UA 会凭空少 2 集，且第 4 集起连 vid 都拿不到。
        JSONObject root = fetchRouterData(url, webClient, WEB_UA_DESKTOP);
        JSONObject pageObj = findLoaderPage(root, "detail_page", "detail_");
        if (pageObj == null) {
            throw new Exception("HG详情数据不可用");
        }
        JSONObject detail = pageObj.optJSONObject("seriesDetail");
        if (detail == null || detail.length() == 0) {
            throw new Exception("HG详情为空");
        }

        String title = firstNonEmpty(optText(detail, "series_name"),
                optText(detail, "series_title"), optText(detail, "name"), seriesId);
        String cover = firstNonEmpty(optText(detail, "series_cover"), optText(detail, "cover"));
        String intro = firstNonEmpty(optText(detail, "series_intro"), optText(detail, "video_desc"));

        List<Episode> episodes = new ArrayList<>();
        JSONArray vids = detail.optJSONArray("vid_list");
        if (vids != null) {
            for (int i = 0; i < vids.length(); i++) {
                String vid = vids.optString(i);
                if (vid == null) continue;
                vid = vid.trim();
                if (vid.isEmpty() || "<nil>".equals(vid)) continue;
                int idx = i + 1;
                episodes.add(new Episode(vid, idx, "第" + idx + "集"));
            }
        }
        AppLog.INSTANCE.d(TAG, "web detail 返回 " + episodes.size() + " 集");
        return new SeriesDetail(seriesId, title, cover, intro, episodes);
    }

    /* ==================== 播放（App 版） ==================== */

    /**
     * 取播放模型：{@code POST /novel/player/video_model/v1/}（video_id 单值）。
     *
     * <p><b>2026-10-14 签名链变更（重要）</b>：播放接口只认完整签名链
     * （x-gorgon + x-helios + x-medusa，且 _rticket 必须抖动到 branch==0），
     * 旧的单段 X-Gorgon 会被判 {@code code -1}。签名 query 用「播放器版本档案」
     * （27 字段，见 {@link PlaybackSigner#defaultDeviceProfile}），不是 App 层档案。
     *
     * <p>请求体（<b>只认 video_id 单值</b>；mixed_video_id_map/数组形态一律
     * {@code 100001 invalid param}）：
     * <pre>
     * {
     *   "video_id": "&lt;分集ID&gt;",
     *   "biz_param": { "detail_page_version":0, "device_level":1,
     *                  "disable_digg_stat":false, "need_all_video_definition":true,
     *                  "need_mp4_align":false, "use_os_player":false,
     *                  "use_server_dns":false, "video_platform":3 }
     * }
     * </pre>
     *
     * <p>三道门槛（2026-10-15 实测）：
     * <ul>
     *   <li>未注册设备回 {@code 200 + 0 字节} 或 {@code 101000 服务异常}——
     *       请求前必须兜注册，且必须带注册下发的 <b>Cookie</b>（只补 Cookie，
     *       不补 x-tt-token：该接口对 token 长度敏感，≥99 字符直接判死）；</li>
     *   <li>网关挡掉时是 200 + 空体：业务码取不到会默认成 0，必须先判空并原地重试；</li>
     *   <li>{@code x-ss-stub} 必须是 body 的 MD5 大写（签名栈已内置）。</li>
     * </ul>
     *
     * <p>响应：{@code data.video_model}（可能是字符串化 JSON）内含
     * {@code fallback_api}——可用播放资源在该地址（见 {@link #fallbackStreamModel}）。
     *
     * @param blockedOut BUG-104：输出参数。true = 本次全部尝试都是「200 空 body」
     *                   且无任何网络级异常（身份被网关判废的强指纹）。
     */
    private JSONObject fetchVideoModel(String vid, String seriesId, AtomicBoolean blockedOut) throws Exception {
        // 取地址前同步兜一次注册：未注册设备一律 200 空 body / 101000。
        // 注册失败不阻塞请求：播放对身份要求松（不在黑名单即可），可继续尝试。
        try {
            DeviceRegister.ensureRegistered(client);
        } catch (Exception e) {
            AppLog.INSTANCE.e(TAG, "注册兜底失败（继续请求）", e);
        }
        // 崩溃取证：真机上「取流前身份」这一行之后进程直接消失（无 Java 崩溃记录），
        // 只有文件日志能看到这个断点，崩溃现场根本没有文件日志可看。这里把每一步
        // 同步写进 logcat（Android 的 crash buffer 在进程被信号杀死后仍可读），
        // 用户下次连 adb / 抓错误报告时就能看到取流死在哪一步。
        crashTrace("取流开始 vid=" + vid);
        // 日志增强（C10）：把身份年龄带进每次取流，便于区分「新身份也不放行」与「老身份被判废」。
        long identityAge = DeviceRegister.identityAgeMs();
        AppLog.INSTANCE.d(TAG, "取流前身份 registered=" + DeviceRegister.registered()
                + (identityAge >= 0L
                ? "，已使用 " + identityAge / (60 * 60 * 1000L) + " 小时"
                : "，年龄未知"));

        // v1 / legacy 共用同一份取流体（mixed_video_id_map + 同一套 biz_param），
        // 统一由 buildPlaybackBodyV1 产出，legacy 兜底发的是同一个体。
        byte[] payload = buildPlaybackBodyV1(vid);

        Exception lastError = null;
        // 区分「网关/身份拦截」（全部 200 + 空 body）与「真·没数据」：
        // 前者是用户能自救的网络问题，后者才是内容侧限制，提示文案必须分开。
        // BUG-104：判定结果只写回调用方传入的局部标记，不再落实例字段。
        blockedOut.set(false);
        // BUG-107：整个 App 通道共享一份总耗时预算，超预算即放弃并上抛真实错误。
        long deadline = System.currentTimeMillis() + APP_CHANNEL_BUDGET_MS;
        int emptyBodyCount = 0;
        int dataResponses = 0;
        // BUG-105：非「200 空 body」的网络异常（连接超时 / DNS 失败 / 5xx）单独计数。
        // 这类失败说明身份本身没问题，换身份救不了，只会白烧一次注册。
        int networkErrorCount = 0;
        // P0 计数修正（依据 retry-budget-audit.md）：预算不足被跳过、业务码异常此前分别被
        // 误记成「空体」与「网络错误」，既污染判据又会砍掉后续重试轮次。这里各立一个计数器。
        int skippedBudgetCount = 0;
        int bizErrorCount = 0;
        // 本次取流的所有播放请求共用这个计数器：c[0] 本轮、c[1] 累计（HG_PLAY_MAX_REQUESTS 硬闸）。
        HG_PLAY_REQ.set(new int[]{0, 0});
        HG_DEFERRED_V5.remove();
        boolean budgetGaveUp = false;
        boolean capTripped = false;
        boolean chainRetried = false;
        boolean paramFatal = false;
        String deferredV5Url = null;
        int attemptCount = Math.min(APP_HOST_ATTEMPTS, HostPool.size());
        int start = HostPool.currentIndex();
        // legacy 兜底在整个 fetchVideoModel 里只打一次：总请求数不得比现在多超过 1 次/轮。
        boolean legacyTried = false;
        // 「自研链重打 v5」挪到本轮 v1 之后（HG_V5_SELF_SIGN_LAST），同样只打一次。
        boolean selfSignLastTried = false;
        // 取流策略（2026-11-11 对齐 HGTV 1.3.6.2 的「主身份 + 备用身份」模型）：
        //  第 1 轮：沿用当前已注册身份，6 域名 × 2 次，空响应逐次小退避；
        //  第 2 轮：整轮空 body → 切到预注册的备用身份（免注册、免风控计数）；
        //  第 3 轮：仍全空才 resetIdentity + 注册全新身份（兼容真·身份黑名单）。
        // 不再「每次取流前都注册新身份」：那会白扔服务端已认识的好身份、每集多付
        // 一次注册耗时，并把请求频率推高（自我放大风控）。取流整体串行
        // （HGTV 的取流信号量同款），避免预取与起播并发放大风控。
        crashTrace("等取流锁，当前线程数=" + Thread.activeCount());
        try {
            MODEL_FETCH_LOCK.acquire();
            crashTrace("拿到取流锁");
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw ie;
        }
        // P0：硬闸上下文从「拿到锁」开始算，保证 finally 一定会摘掉（中断上抛时不会留在
        // 线程上把后续内容接口的 appPost 误计入取流预算）。
        HG_PLAY_ACTIVE.set(Boolean.TRUE);
        try {
            try {
        outer:
        for (int round = 1; round <= 3; round++) {
            // P0：HG_PLAY_MAX_REQUESTS 是「每轮」硬闸——每轮开始清零本轮计数（累计数保留给日志）。
            int[] capCounter = HG_PLAY_REQ.get();
            if (capCounter != null) capCounter[0] = 0;
            // 2026-11-24：老端点被站点整段封禁（200 空体，换身份/域名无效），
            // 上游已迁移到 v5 端点。v5 是唯一可能成功的主路径；v1 保留在 v5
            // 也全空时做最后一搏（上游回切时的快速恢复路径，代价是几秒）。
            if (System.currentTimeMillis() >= deadline) { budgetGaveUp = true; break outer; } // BUG-107
            // 本轮 v5 的目标 URL / 体：留给「本轮最末一步自研链重打」（v1 之后）。
            String roundV5Url = null;
            byte[] roundV5Body = null;
            {
                crashTrace("构建 v5 body round=" + round);
                byte[] v5Body = null;
                try {
                    v5Body = gzip(buildV5Body(vid));
                    crashTrace("v5 body 就绪 len=" + v5Body.length);
                } catch (Exception e) {
                    AppLog.INSTANCE.e(TAG, "v5 body 构建失败（继续 v1 路径）", e);
                }
                if (v5Body != null) {
                    // 配置里可以同时声明多条播放路由（v5_playback / v5_playback_*），
                    // 依次尝试：官方换路径时只改 endpoints.json，不用重新发版。
        crashTrace("v5 路由开始，候选数=" + EndpointConfig.INSTANCE.playbackUrls(v5PlayerUrl()).size());
                    boolean spoofTried = false;
                    boolean detailProbed = false;
                    String firstV5Url = null;
                    for (String v5Url : EndpointConfig.INSTANCE.playbackUrls(v5PlayerUrl())) {
                        // 预算检查：18 条路由 × 每次最多 28s 超时会吃掉几分钟，
                        // 用户看到的是「一直转圈」。超预算立刻收手走兜底。
                        if (System.currentTimeMillis() >= deadline) {
                            AppLog.INSTANCE.d(TAG, "v5 路由预算耗尽，剩余路由跳过");
                            break;
                        }
                        // 【DETAIL_PARAM_FIX】playback 候选里混进了详情端点（v5_playback_video_detail /
                        // v5_playback_multi_detail / v5_playback_detail_preload）。它们只认单数 series_id，
                        // 且只回剧集元数据（无 video_model）：有 series_id 就按正形发一次，没有就跳过，
                        // 不再拿播放体去打（旧行为 100001 "series_ids invalid"）。
                        if (isDetailEndpointUrl(v5Url)) {
                            String sid = seriesId == null ? "" : seriesId.trim();
                            AppLog.INSTANCE.d(TAG, "HgDetail req=" + v5Path(v5Url)
                                    + " params=" + (!DETAIL_PARAM_FIX
                                    ? "video_id,content_type,biz_param(legacy)"
                                    : (sid.isEmpty() || detailProbed
                                    ? "skip(series_id unavailable)" : "series_id,content_type")));
                            if (!DETAIL_PARAM_FIX) {
                                // 开关关闭：保留修复前的旧路径（播放体直发详情端点），供 A/B
                            } else if (sid.isEmpty() || detailProbed || detailShapeProbed) {
                                continue;
                            } else {
                                detailProbed = true;
                                detailShapeProbed = true;
                                try {
                                    JSONObject meta = playbackPostV5(v5Url,
                                            gzip(detailRequestJson(sid).toString().getBytes("UTF-8")),
                                            0, deadline);
                                    JSONObject dm = meta == null ? null : extractVideoModel(meta, vid);
                                    if (dm != null) {
                                        AppLog.INSTANCE.d(TAG, "取流成功(详情端点) 路由=" + v5Url + " vid=" + vid);
                                        DeviceRegister.maybeRefillBackupsAsync(client);
                                        return dm;
                                    }
                                    AppLog.INSTANCE.d(TAG, "HgDetail resp code="
                                            + (meta == null ? "empty" : String.valueOf(meta.optInt("code", 0)))
                                            + " 详情端点只回元数据，继续下一条路由");
                                } catch (HgBudgetSkipException b) {
                                    skippedBudgetCount++;
                                    AppLog.INSTANCE.d(TAG, "HG_BUDGET 跳过详情端点（预算不足） 路由=" + v5Url);
                                } catch (Exception de) {
                                    AppLog.INSTANCE.d(TAG, "HgDetail 失败: "
                                            + (de.getMessage() == null ? "" : de.getMessage()));
                                }
                                continue;
                            }
                        }
                        if (firstV5Url == null) firstV5Url = v5Url;
                        JSONObject json = null;
                        try {
                            if (HG_EMPTY_DEFER_V1) {
                                // P0（retry-budget-audit.md）：每条 v5 路由只发 1 次；空体立即转
                                // legacy/v1，不再对同一 URL 做 48 次重试，也不在 Once 内部换栈重打。
                                json = playbackPostV5Once(v5Url, v5Body, 0, deadline, "v5", 0L,
                                        false, true);
                            } else {
                                // 旧行为：空体专用重试（48 次 / 45s / 换主机 / 指数退避+抖动），
                                // 首个非空 body 立即返回。见 playbackPostV5RetryEmpty（stage=v5）。
                                json = playbackPostV5RetryEmpty(v5Url, v5Body, 0, deadline,
                                        HG_V5_SELF_SIGN_LAST);
                            }
                        } catch (Exception e) {
                            lastError = e;
                            networkErrorCount++;
                            reportHostFailure(v5Url, e);
                            AppLog.INSTANCE.d(TAG, "v5 路由失败 " + v5Url + ": "
                                    + (e.getMessage() == null ? "" : e.getMessage()));
                            continue;
                        }
                        if (json == null) {
                            emptyBodyCount++;
                            lastError = new Exception("播放接口空响应");
                            // 假设备档案自愈通道（2026-12-02）：真机档案被打回 200 空 body 时，
                            // 换标准手机档案再打一次同一路由。台架对拍当时能把「全空」变回 26KB body。
                            // 但线上 118 个抓取 / 9767 次请求统计：假档案 3893 次仅 2 次成功（0.05%），
                            // 真档案 5874 次 166 次成功（2.83%）——它是"活着但几乎无效"的噪声源，
                            // 还会污染下游归因。故默认关闭：两个开关都为 true 才允许补打。
                            // P0：defer 模式（默认）下也关闭——空体后不得再重复打同一 v5 URL。
                            if (!HG_EMPTY_DEFER_V1 && FakeProfile.FAKE_PROFILE_ENABLED
                                    && FakeProfile.FAKE_PROFILE_RETRY_ONCE && !spoofTried) {
                                spoofTried = true;
                                try {
                                    JSONObject sp = playbackPostV5Once(v5Url, v5Body, 1, deadline, "v5");
                                    if (sp != null) {
                                        JSONObject spModel = extractVideoModel(sp, vid);
                                        if (spModel != null) {
                                            AppLog.INSTANCE.d(TAG, "取流成功(v5/换档案自愈) 路由="
                                                    + v5Url + " 空body=" + emptyBodyCount + " vid=" + vid);
                                            DeviceRegister.maybeRefillBackupsAsync(client);
                                            return spModel;
                                        }
                                    }
                                } catch (Exception ignoreSpoof) {
                                    AppLog.INSTANCE.d(TAG, "换档案自愈失败 " + ignoreSpoof.getMessage());
                                }
                            }
                            if (HG_EMPTY_DEFER_V1) {
                                // P0：空体后先走 legacy/v1（下面紧接着就是 v1 循环），自研链延迟到
                                // v1 之后再最多重打 1 次——不再在同一 URL 上反复烧请求。
                                deferredV5Url = v5Url;
                                AppLog.INSTANCE.d(TAG, "HG_BUDGET v5 空体，转 v1/legacy（不再重打同一 URL） url="
                                        + withoutQuery(v5Url));
                                break;
                            }
                            continue;
                        }
                        JSONObject model = extractVideoModel(json, vid);
                        if (model != null) {
                            AppLog.INSTANCE.d(TAG, "取流成功(v5) 路由=" + v5Url
                                    + " 空body=" + emptyBodyCount + " vid=" + vid);
                            DeviceRegister.maybeRefillBackupsAsync(client);
                            return model;
                        }
                        lastError = new Exception("HG播放信息为空");
                    }

                    // 记下本轮 v5 目标，留给「v1 之后最后一步自研链重打」
                    roundV5Url = firstV5Url;
                    roundV5Body = v5Body;
                    // ★ legacy 兜底：v5 空体后的第一顺位，整个 fetch 只打 1 次。
                    // 证据：46 份线上日志 2520 条取流请求里 7 条成功全部来自这条路由，且都发生在 32 位机；
                    // v5 的 53 条成功全部集中在 4 台设备、32 位机上 1198 条空 —— 换路由比换签名栈更有戏。
                    if (HG_LEGACY_FALLBACK_ENABLED && !legacyTried
                            && dataResponses == 0 && emptyBodyCount > 0) {
                        legacyTried = true;
                        try {
                            JSONObject lg = playbackPostLegacy(vid, gzip(buildPlaybackBodyV1(vid)), deadline);
                            JSONObject lgModel = lg == null ? null : extractVideoModel(lg, vid);
                            if (lgModel != null) {
                                AppLog.INSTANCE.d(TAG, "取流成功(legacy) 路由=multi_video_model/v1 空body="
                                        + emptyBodyCount + " vid=" + vid);
                                DeviceRegister.maybeRefillBackupsAsync(client);
                                return lgModel;
                            }
                            lastError = new Exception("legacy 兜底空响应");
                        } catch (Exception le) {
                            lastError = le;
                            AppLog.INSTANCE.d(TAG, "HG_LEGACY 异常 " + brief(le.getMessage(), 160));
                        }
                    }
                    // 签名参数自愈（2026-12-05）：v5 路由全部返回 200 空 body 且无网络级
                    // 异常时，先怀疑「服务端收紧了签名内部字段」（如 medusa field21）。
                    // 这里小范围试探，命中即采纳并返回——不必发版，也不必等用户换设备。
                    // 必须放在 v1 兜底之前：v1 路径失败会直接抛异常跳出本方法。
                    // 判据只看「有没有任何一条非空响应」+「出现过 200 空 body」：
                    // 其它路由上的业务码错误（如 video_detail 的 100001）不代表链路坏，
                    // 若把它们算进来，收紧签名时自愈就会被永久跳过。
                    if (dataResponses == 0 && emptyBodyCount > 0
                            && !selfHealTried.getAndSet(true)) {
                        JSONObject healed = signatureSelfHeal(vid);
                        if (healed != null) return healed;
                    }
                }
            }
            for (int i = 0; i < attemptCount; i++) {
                if (System.currentTimeMillis() >= deadline) { budgetGaveUp = true; break outer; } // BUG-107
                String host = HostPool.at(start + i);
                // 同一域名内先按 EMPTY_BODY_RETRIES 重试「200 空 body」——
                // 该现象实测是瞬时的（同域名再发一次往往就有数据）。
                for (int r = 0; r <= EMPTY_BODY_RETRIES; r++) {
                    JSONObject json;
                    try {
                        json = playbackPost(host + "/novel/player/multi_video_model/v1/", payload,
                                deadline, "v1");
                    } catch (HgBudgetSkipException b) {
                        // P0：预算耗尽后 v1 请求根本没发出去——不计空体、不计网络错。
                        skippedBudgetCount++;
                        budgetGaveUp = true;
                        lastError = b;
                        AppLog.INSTANCE.d(TAG, "HG_BUDGET 跳过 v1 域名（预算不足） host="
                                + hostOnly(host));
                        break;
                    } catch (V1BizException be) {
                        // P0 计数修正：v1 业务码异常单独计 bizerror，不再算网络错误、不砍轮次
                        // （100001 参数错除外，重试无意义）。
                        bizErrorCount++;
                        lastError = be;
                        AppLog.INSTANCE.d(TAG, "HG_BUDGET v1 业务码错误 code=" + be.bizCode
                                + " host=" + hostOnly(host) + "（不计网络错误）");
                        if (be.bizCode == 100001) { paramFatal = true; break; }
                        continue;
                    } catch (Exception e) {
                        lastError = e;
                        networkErrorCount++; // BUG-105：真·网络错误，不是身份指纹
                        break; // 该域名本次不可用，换域名
                    }
                    if (json == null) {
                        emptyBodyCount++;
                        lastError = new Exception("播放接口空响应");
                        // 逐次加大退避：立即重发只会 60ms 连发十几下，
                        // 把本可一次成功的抖动放大成持续空响应。
                        sleepQuiet(200L * (r + 1));
                        continue; // 网关挡掉：退避后原地重试
                    }
                    dataResponses++;
                    JSONObject model = extractVideoModel(json, vid);
                    if (model != null) {
                        HostPool.reportSuccess(host);
                        // 诊断锚点：线上据此统计「空 body 多但最终成功」的比例。
                        AppLog.INSTANCE.d(TAG, "取流成功 round=" + round
                                + " 空body=" + emptyBodyCount + " vid=" + vid);
                        // 成功后后台补一个备用身份（池不满且冷却已过才会真正发请求）
                        DeviceRegister.maybeRefillBackupsAsync(client);
                        return model;
                    }
                    lastError = new Exception("HG播放信息为空");
                    break; // 响应正常但没模型：换域名
                }
                HostPool.reportFailure(host);
                // 域名之间的最小间隔：避免同一身份在 1 秒内打出 10+ 个取流请求。
                if (i + 1 < attemptCount) sleepQuiet(120L);
            }

            // ★ 最后一步：自研链重打 v5（HG_V5_SELF_SIGN_LAST，整个 fetch 只打 1 次）。
            // 32 位包里 msSigned 恒 false、这里结构上不成立；只有 metasec 可用机型才会在
            // v5 / legacy / v1 全空后补这一枪 —— 顺序按要求排到最后。
            if (HG_V5_SELF_SIGN_LAST && !selfSignLastTried
                    && dataResponses == 0 && emptyBodyCount > 0
                    && roundV5Body != null && roundV5Url != null
                    && com.houg.tv.sign.metasec.MetasecSigner.supported()
                    && !com.houg.tv.sign.metasec.MetasecSigner.signDisabled()) {
                selfSignLastTried = true;
                try {
                    JSONObject sf = playbackPostV5SelfSign(roundV5Url, roundV5Body, deadline);
                    JSONObject sfModel = sf == null ? null : extractVideoModel(sf, vid);
                    if (sfModel != null) {
                        AppLog.INSTANCE.d(TAG, "取流成功(v5/自研链最后) 路由=" + roundV5Url
                                + " 空body=" + emptyBodyCount + " vid=" + vid);
                        DeviceRegister.maybeRefillBackupsAsync(client);
                        return sfModel;
                    }
                } catch (Exception sfe) {
                    lastError = sfe;
                    AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 末位自研链重打异常 " + brief(sfe.getMessage(), 160));
                }
            }
            // P0 自愈顺序（retry-budget-audit.md）：v5 空体 → 先走上面的 v1/legacy，
            // 再最多 1 次自研链重打 v5。修前 12s 自愈排在这一步之前，必然把预算吃光。
            if (HG_EMPTY_DEFER_V1 && deferredV5Url != null && dataResponses == 0 && !chainRetried
                    && HG_DEFERRED_V5.get() != null) {
                chainRetried = true;
                try {
                    AppLog.INSTANCE.d(TAG, "HG_BUDGET 空体后按序重打自研链 v5 url="
                            + withoutQuery(deferredV5Url));
                    JSONObject chained = hgSendDeferredChain(deadline);
                    if (chained != null) {
                        JSONObject chainedModel = extractVideoModel(chained, vid);
                        if (chainedModel != null) {
                            AppLog.INSTANCE.d(TAG, "取流成功(v5/自研链延迟重打) 空body="
                                    + emptyBodyCount + " vid=" + vid);
                            DeviceRegister.maybeRefillBackupsAsync(client);
                            return chainedModel;
                        }
                        lastError = new Exception("HG播放信息为空");
                    } else {
                        emptyBodyCount++;
                        lastError = new Exception("播放接口空响应");
                    }
                } catch (HgBudgetSkipException b) {
                    skippedBudgetCount++;
                    budgetGaveUp = true;
                    lastError = b;
                } catch (V5BizException be) {
                    bizErrorCount++;
                    lastError = be;
                } catch (Exception ce) {
                    networkErrorCount++;
                    lastError = ce;
                }
            }
            if (round < 3) {
                if (dataResponses > 0 || budgetGaveUp || paramFatal
                        || (emptyBodyCount == 0 && bizErrorCount == 0) || networkErrorCount > 0) {
                    // 已有有效数据 / 预算已耗尽 / 参数致命错 / 没有任何 200 空 body /
                    // 混入了真·网络错误（超时、DNS、5xx）
                    // ——都不是「身份被判废」的强指纹，换身份救不了（BUG-105）；
                    // 其中「没有任何空体、只有业务码错」不再砍轮次（P0 计数修正）。
                    break;
                }
                if (!IDENTITY_ROTATION_ENABLED) {
                    // 2026-12-04：红果已对新注册身份全面回 200 空 body（台架 12 组
                    // body×档案×域名 组合全空、settings 预热后仍空）。此时轮换身份
                    // 不是解药而是毒药：老身份（注册得早）偶尔能过，新身份必空，
                    // 2.3.7 让每台设备都轮换，直接把用户推进「必空」状态。
                    // 因此这里只退避重试，绝不再 resetIdentity / 换备用身份。
                    if (round >= 2 && DeviceRegister.switchToAgedBackup(AGED_IDENTITY_MIN_AGE_MS)) {
                        AppLog.INSTANCE.e(TAG, "第 " + round + " 轮全部 200 空 body（" + emptyBodyCount
                                + " 次）→ 切到已养熟的备用身份 device_id=" + DeviceRegister.deviceId(), null);
                        start = HostPool.currentIndex();
                        sleepQuiet(600L);
                    } else {
                        AppLog.INSTANCE.e(TAG, "第 " + round + " 轮全部 200 空 body（"
                                + emptyBodyCount + " 次）→ 保留当前身份退避重试（不新注册身份）", null);
                        sleepQuiet(round == 1 ? 1200L : 2000L);
                    }
                } else if (round == 1) {
                    // HGTV 同款：整轮空 body 先切预注册的备用身份（免注册、免风控计数）；
                    // 没有备用身份才退避后原身份重试（空 body 也可能只是瞬时抖动）。
                    if (DeviceRegister.switchToBackup()) {
                        AppLog.INSTANCE.e(TAG, "第 1 轮全部 200 空 body（" + emptyBodyCount
                                + " 次）→ 切备用身份 device_id=" + DeviceRegister.deviceId(), null);
                        start = HostPool.currentIndex();
                        sleepQuiet(300L);
                    } else {
                        AppLog.INSTANCE.e(TAG, "第 1 轮全部 200 空 body（" + emptyBodyCount
                                + " 次）→ 无备用身份，保留原身份退避 2s 重试", null);
                        sleepQuiet(2000L);
                    }
                } else {
                    try {
                        DeviceRegister.resetIdentity();
                        DeviceRegister.registerNow(client);
                        AppLog.INSTANCE.e(TAG, "前 2 轮全部 200 空 body → 换新设备身份做最后一轮"
                                + "（新 device_id=" + DeviceRegister.deviceId() + "）", null);
                        start = HostPool.currentIndex();
                        sleepQuiet(1000L);
                    } catch (Exception e) {
                        AppLog.INSTANCE.e(TAG, "换新设备身份失败，不再重试播放接口", e);
                        break;
                    }
                }
            }
        }

        // 兜底：旧 multi_video_model/preload 路径（2026-10-14 已下线，保留以防回切）
        // BUG-107：预算已耗尽就不再补这一跳（它同样要签名 + 走网络，救不回来还拖时间）。
        if (!budgetExhausted(deadline, LEGACY_PHASE_MIN_MS, "legacy preload")) {
            try {
                JSONObject legacyBiz = new JSONObject();
                legacyBiz.put("need_all_video_definition", true);
                legacyBiz.put("video_platform", 1024);
                JSONObject map = new JSONObject();
                map.put("1004", new JSONArray().put(vid));
                JSONObject legacy = new JSONObject();
                legacy.put("biz_param", legacyBiz);
                legacy.put("dr_scene", "preload");
                legacy.put("mixed_video_id_map", map);
                JSONObject root = appPost("/novel/player/multi_video_model/preload/v1/",
                        legacy.toString(), false, deadline);
                if (root == null) emptyBodyCount++; else dataResponses++;
                JSONObject model = extractVideoModel(root, vid);
                if (model != null) return model;
            } catch (HgBudgetSkipException b) {
                // P0：预算不足跳过 ≠ 空体。
                skippedBudgetCount++;
                budgetGaveUp = true;
                lastError = b;
            } catch (V1BizException be) {
                // P0 计数修正：legacy preload 的业务码也单独计 bizerror，不算网络错误。
                bizErrorCount++;
                lastError = be;
                AppLog.INSTANCE.d(TAG, "HG_BUDGET legacy preload 业务码错误 code=" + be.bizCode);
                if (be.bizCode == 100001) paramFatal = true;
            } catch (Exception e) {
                lastError = e;
                networkErrorCount++; // BUG-105：网络级失败，不是「全空 body」指纹
            }
        } else {
            // P0（retry-budget-audit.md）：legacy 这一跳被预算检查直接跳过——不是空体，
            // 记 skipped_budget 并允许后面那 1 次「最小兜底通道」继续打。
            skippedBudgetCount++;
            budgetGaveUp = true;
            AppLog.INSTANCE.d(TAG, "HG_BUDGET 跳过 legacy preload（预算不足，转最小兜底）");
        }
        // 救援矩阵（2026-12-02 线上第二批失败样本）：小米/海信/TCL 等电视盒子在
        // /novel/player/video_model/v1/ 上恒定 200 空 body（origin=200，上游回空），
        // 换身份、换域名、换机型档案都救不回来，但服务端对「官方 App 的请求体」
        // 单独放行。这里按 body × 档案 × 域名 逐条试，命中即返回并把命中组合写日志。
        if (System.currentTimeMillis() < deadline) {
            JSONObject rescued = rescueMatrix(vid, deadline);
            if (rescued != null) return rescued;
        }
            } catch (HgReqCapError capErr) {
                // P0：请求数硬闸——立即终止本轮所有剩余尝试（含 legacy/救援），记录原因。
                capTripped = true;
                lastError = new Exception(capErr.getMessage());
                AppLog.INSTANCE.e(TAG, "HG_BUDGET 硬闸终止本次取流 stage=" + capErr.stage
                        + " reqs=" + hgPlayReqCount() + " cap=" + HG_PLAY_MAX_REQUESTS, null);
            }
        } finally {
            MODEL_FETCH_LOCK.release();
            // P0：结束本次取流上下文——停用硬闸并把挂起的空体现场清掉（计数器保留到方法末尾出日志）。
            HG_PLAY_ACTIVE.remove();
            HG_DEFERRED_V5.remove();
        }

        // P0（retry-budget-audit.md）：预算/硬闸提前放弃时，仍保留 1 次 legacy/v1 兜底。
        // 只发 1 次、6s 超时、不参与任何重试循环——修前这里会被 budgetExhausted 整段跳过，
        // 用户连唯一可能成功的旧通道都没打到。放在 v1/legacy/救援之后、自愈之前。
        if (HG_BUDGET_LAST_RESORT && dataResponses == 0
                && (budgetGaveUp || capTripped || System.currentTimeMillis() >= deadline)) {
            try {
                JSONObject lastResort = hgBudgetLastResortV1(payload);
                if (lastResort != null) {
                    dataResponses++;
                    JSONObject lrModel = extractVideoModel(lastResort, vid);
                    if (lrModel != null) {
                        AppLog.INSTANCE.d(TAG, "取流成功(预算耗尽后 v1 兜底) vid=" + vid);
                        DeviceRegister.maybeRefillBackupsAsync(client);
                        return lrModel;
                    }
                } else {
                    emptyBodyCount++;
                    lastError = new Exception("播放接口空响应");
                }
            } catch (V1BizException be) {
                bizErrorCount++;
                lastError = be;
            } catch (Exception e) {
                networkErrorCount++;
                lastError = e;
            }
        }

        // 一次非空响应都没拿到、且全是 200 空 body → 判定为设备身份/网络问题
        // （服务端对该 identity 不放行，统一回 200 空 body），交给上层出对应文案。
        // 注意：不再要求 registered()——已注册但被判废的身份同样会全空 body，
        // 若仍按「未注册才报身份问题」判断，这类用户会被误导成「该集未开放」。
        // BUG-105：混入任何网络级异常都不算身份指纹（空 body 只是「没说话」，
        // 超时/DNS/5xx 说明链路本身有问题，换身份解决不了）。
        // 签名参数自愈：全空 body 且无网络级异常时，先怀疑「服务端收紧了签名字段」。
        // 只在本进程尝试一次，避免每次起播都扫一遍候选（每台设备只付一次成本）。
        // P0（retry-budget-audit.md）：自愈必须排在 v1/legacy/救援之后，且总耗时 ≤3s，
        // 不能再像修前那样排在最前面用 12s 把预算吃光（顺序与上限见 signatureSelfHeal）。
        try {
            if (dataResponses == 0 && emptyBodyCount > 0 && networkErrorCount == 0
                    && !selfHealTried.getAndSet(true)) {
                JSONObject healed = signatureSelfHeal(vid);
                if (healed != null) return healed;
            }
        } catch (HgReqCapError capErr) {
            AppLog.INSTANCE.e(TAG, "HG_BUDGET 自愈触发请求硬闸，已终止 stage=" + capErr.stage, null);
        }
        boolean blocked = dataResponses == 0 && emptyBodyCount > 0
                && networkErrorCount == 0 && bizErrorCount == 0;
        blockedOut.set(blocked); // BUG-104：只影响本次取流的文案判定
        if (blocked) {
            lastBlockedVid = vid;
            maybeAutoDiag(vid);
        }
        if (blocked) {
            AppLog.INSTANCE.e(TAG, "App 播放通道 " + emptyBodyCount
                    + " 次全部返回 200 空 body（已退避重试多轮）| "
                    + "device_id=" + DeviceRegister.deviceId(), null);
        }
        AppLog.INSTANCE.e(TAG, "HG_BUDGET 取流汇总 empty=" + emptyBodyCount
                + " skipped_budget=" + skippedBudgetCount
                + " bizerror=" + bizErrorCount
                + " network=" + networkErrorCount
                + " reqs=" + hgPlayReqCount() + " cap/round=" + HG_PLAY_MAX_REQUESTS
                + " budget_gave_up=" + budgetGaveUp
                + " cap_tripped=" + capTripped, null);
        AppLog.INSTANCE.e(TAG, "videoModel 取流失败 vid=" + vid, lastError);
        throw lastError != null ? lastError : new Exception("HG播放信息为空");
    }

    /**
     * 带缓存 + 并发合并的 video_model 取流。
     *
     * @param fromCacheOut 可选输出：true = 本次用的是缓存里的模型（调用方据此判断
     *                     fallback_api 是否已过期）。可为 null。
     */
    private JSONObject cachedVideoModel(String vid, String seriesId, AtomicBoolean blockedOut,
                                        boolean[] fromCacheOut) throws Exception {
        // 锁内只做 map 操作（accessOrder 的 get 会改链表），日志与判定放到锁外
        PlayModelEntry entry;
        synchronized (playModelCache) {
            entry = playModelCache.get(vid);
            if (entry != null && System.currentTimeMillis() - entry.at > PLAY_MODEL_TTL_MS) {
                playModelCache.remove(vid);
                entry = null;
            }
        }
        if (entry != null) {
            long age = System.currentTimeMillis() - entry.at;
            AppLog.INSTANCE.d(TAG, "取流命中缓存 vid=" + vid + " 年龄=" + (age / 1000) + "s");
            blockedOut.set(false);
            if (fromCacheOut != null) fromCacheOut[0] = true;
            return entry.model;
        }
        if (fromCacheOut != null) fromCacheOut[0] = false;

        // 并发合并：同 vid 只有一个真正的取流任务，其余线程等它的结果。
        FutureTask<PlayModelResult> task;
        boolean owner = false;
        synchronized (playModelInflight) {
            task = playModelInflight.get(vid);
            if (task == null) {
                final String target = vid;
                task = new FutureTask<PlayModelResult>(new Callable<PlayModelResult>() {
                    @Override
                    public PlayModelResult call() throws Exception {
                        AtomicBoolean blocked = new AtomicBoolean(false);
                        JSONObject model = fetchVideoModel(target, seriesId, blocked);
                        return new PlayModelResult(model, blocked.get());
                    }
                });
                playModelInflight.put(vid, task);
                owner = true;
            }
        }
        if (owner) {
            // 发起方在当前线程跑：预热与起播本来就都在 IO 线程，不额外占线程
            task.run();
        }
        PlayModelResult result;
        try {
            result = task.get();
            // 先落缓存再摘除 inflight：否则存在「已摘表、缓存未写」的微窗口——
            // 此刻进来的第三条线程既看不到缓存、也看不到在途任务，会白打一整条空 body 链。
            blockedOut.set(result.blocked);
            if (result.model != null) {
                synchronized (playModelCache) {
                    playModelCache.put(vid, new PlayModelEntry(result.model, System.currentTimeMillis()));
                }
            }
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw ee;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new Exception("取流被中断", ie);
        } finally {
            synchronized (playModelInflight) {
                if (playModelInflight.get(vid) == task) playModelInflight.remove(vid);
            }
        }
        return result.model;
    }

    /** 作废某个 vid 的取流缓存（地址/档位可能已变，需要重新取）。 */
    private void invalidatePlayModel(String vid) {
        synchronized (playModelCache) {
            playModelCache.remove(vid);
        }
    }

    /**
     * 预热播放模型（详情页在 IO 线程调用）：把「200 空 body 墙」提前到用户还在选集的
     * 时候，播放页起播时直接命中缓存。
     *
     * <p>失败静默——预热只承担提速，不承担任何用户可见结果；真正的错误由播放页走
     * 同一条链路时按原有文案上抛。与播放页同 vid 的并发请求会被合并，不会重复打墙。
     */
    public void prewarmVideoModel(String vid) {
        if (vid == null || vid.isEmpty()) return;
        try {
            cachedVideoModel(vid, "", new AtomicBoolean(false), null);
            AppLog.INSTANCE.d(TAG, "预热播放模型完成 vid=" + vid);
        } catch (Exception e) {
            AppLog.INSTANCE.d(TAG, "预热播放模型失败（忽略） vid=" + vid
                    + " reason=" + e.getMessage());
        }
    }

    /**
     * 取流链路的路标：同时写文件日志和 logcat。
     *
     * <p>线上 32 位设备（MI PAD / q201）日志每次都停在「取流前身份」这一行之后，
     * 进程直接消失且没有任何 Java 崩溃记录——原生层崩或被系统 ANR 杀都不会走进
     * UncaughtExceptionHandler，用户看到的就是「播放时闪退」。
     * 文件日志只有在进程正常杀死时才可靠落盘，所以这里额外打 logcat（crash buffer
     * 在信号杀死后仍保留），保证下一次崩溃现场至少有路标可查。
     */
    private static void crashTrace(String step) {
        String line = "[TRACE] " + step + " @ " + Thread.currentThread().getName();
        try {
            android.util.Log.i("HgTrace", line);
        } catch (Throwable ignore) {
        }
        AppLog.INSTANCE.d(TAG, line);
    }

    /** 取流重试间的小退避：绝不抛中断（吞掉并恢复中断标记），失败不影响主流程。 */
    private static void sleepQuiet(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 剩余预算（ms），可能为负；所有预算判断统一走这个口径，便于日志对账。 */
    private static long budgetLeft(long deadline) {
        return deadline - System.currentTimeMillis();
    }

    /**
     * 进入某个网络阶段前的预算闸门：剩余不足 {@code minMs} 就放弃该阶段（并打日志）。
     *
     * <p><b>为什么不能只在循环头检查</b>：单条 v5 路由最多发 3 个 HTTP
     * （metasec 首发 + AP 就绪重签 + 自研链重打），裸 client 单请求最坏
     * 8s(connect) + 20s(read) = 28s；「循环头刚刚通过」之后仍可能再吃 84s。
     * 所以每个阶段入口必须有独立的最低余量门槛，宁可早放弃也不要越界。
     *
     * @return true = 预算已不足以进入该阶段，调用方应直接放弃（已打日志）
     */
    private static boolean budgetExhausted(long deadline, long minMs, String phase) {
        long left = budgetLeft(deadline);
        if (left < minMs) {
            AppLog.INSTANCE.e(TAG, "取流预算耗尽，放弃阶段 " + phase
                    + " | 剩余=" + left + "ms 需要>=" + minMs + "ms", null);
            return true;
        }
        return false;
    }

    /** v5 播放取流端点（2026-11-24 上游迁移后的可用地址，仅 a 域名）。 */
    private static final String V5_PLAYER_URL = PlaybackSignerV5.base();

    /** v5 取流端点：优先用 endpoints.json 配置，失败自动轮换域名 */
    private static String v5PlayerUrl() {
        return EndpointConfig.INSTANCE.apiUrl("v5_playback", V5_PLAYER_URL);
    }

    /** v5 取流 body：HGTV 1.3.9.3 model-direct（/novel/player/video_model/v1/）同款。 */
    private static byte[] buildV5Body(String vid) throws Exception {
        JSONObject bizParam = new JSONObject();
        bizParam.put("detail_page_version", 0);
        // 音画不同步修复（9344c0c）：device_level 统一为 1，让服务端下发完整 HEVC 档位梯子，
        // 低端设备可降到 360/480/540/720 而非只能硬扛 1080p 导致解码追不上音频。
        bizParam.put("device_level", 1);
        bizParam.put("disable_digg_stat", false);
        bizParam.put("disable_video_relate_book", false);
        bizParam.put("from_video_id", "");
        bizParam.put("need_all_video_definition", true);
        bizParam.put("need_mp4_align", false);
        bizParam.put("use_os_player", false);
        bizParam.put("use_server_dns", true);
        bizParam.put("use_server_dns_scene", "cold_start_stage");
        bizParam.put("source", 4);
        bizParam.put("video_platform", 1024);
        JSONObject body = new JSONObject();
        body.put("video_id", vid);
        body.put("content_type", 1004);
        body.put("biz_param", bizParam);
        return body.toString().getBytes(UTF8);
    }

    // v1 / legacy 共用的取流体（mixed_video_id_map + biz_param）：搬自 fetchVideoModel 里原来内联的那份，
    // 只搬不改成两份，避免参数漂移（100001 那次就是两份 biz_param 走岔了）。
    private static byte[] buildPlaybackBodyV1(String vid) throws Exception {
        JSONObject bizParam = new JSONObject();
        bizParam.put("detail_page_version", 0);
        // device_level 决定服务端下发哪条档位梯子（2026-11-20 实测）：
        //   level 2/3 → 低档全是 bytevc2(AV1/VVC，Android 无解码器)，HEVC 只有 1080p 一档，
        //               于是「低端限高 720p」「软解降一档」全都无档可降，老设备只能硬扛
        //               1080p HEVC → 视频解码追不上（画面重复、音频继续、音画错位）；
        //   level 1/4 → 整条梯子都是 bytevc1(HEVC)：640/854/960/1280/1920，
        //               改 codec_type=1 后为 h265 同档，降档逻辑才真正生效。
        // 强设备仍拿最高档 1920，观感不变，故统一用 1。
        bizParam.put("device_level", 1);
        bizParam.put("disable_digg_stat", false);
        bizParam.put("need_all_video_definition", true);
        bizParam.put("need_mp4_align", false);
        bizParam.put("use_os_player", false);
        bizParam.put("use_server_dns", false);
        bizParam.put("disable_video_relate_book", false);
        // 1024 = 电视端/播放器通道值，multi_video_model 只认这个组合（实测 3 / 0 均报
        // 100001 "video platform invalid, param:0"）。
        bizParam.put("video_platform", 1024);

        JSONObject idMap = new JSONObject();
        idMap.put("1", new JSONArray().put(vid));
        JSONObject body = new JSONObject();
        body.put("biz_param", bizParam);
        body.put("mixed_video_id_map", idMap);
        return body.toString().getBytes(UTF8);
    }

    /** GZIP（确定头：mtime=0、OS=255），v5 取流 body 用。 */
    private static byte[] gzip(byte[] data) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{0x1f, (byte) 0x8b, 8, 0, 0, 0, 0, 0, 0, (byte) 0xff}, 0, 10);
        java.util.zip.Deflater def = new java.util.zip.Deflater(6, true);
        try {
            def.setInput(data);
            def.finish();
            byte[] buf = new byte[4096];
            while (!def.finished()) {
                int n = def.deflate(buf);
                out.write(buf, 0, n);
            }
        } finally {
            def.end();
        }
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(data);
        long v = crc.getValue();
        for (int i = 0; i < 4; i++) out.write((int) ((v >>> (8 * i)) & 255));
        long isz = data.length;
        for (int i = 0; i < 4; i++) out.write((int) ((isz >>> (8 * i)) & 255));
        return out.toByteArray();
    }

    /**
     * v5 播放器签名通道（2026-11-24 端点迁移）：PlaybackSignerV5（gzip body +
     * x-khronos/x-helios/x-medusa）+ 设备注册 Cookie。返回 null 表示「200 + 空 body」。
     */
    /** 空包时自动跑对拍（6 小时一次），结果进日志 */
    private void maybeAutoDiag(final String vid) {
        long now = System.currentTimeMillis();
        if (now - lastDiagAt < DIAG_INTERVAL_MS) return;
        lastDiagAt = now;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    lastDiagReport = buildDiagReport(vid);
                    AppLog.INSTANCE.d(TAG, "[DIAG] " + lastDiagReport);
                } catch (Throwable t) {
                    AppLog.INSTANCE.e(TAG, "[DIAG] 对拍异常", t);
                }
            }
        }, "auto-diag").start();
    }

    /** 日志上传时取对拍报告（没有就现跑一份） */
    public String diagReportForLog(String vid) {
        String r = lastDiagReport;
        if (r != null && !r.isEmpty()) return r;
        try {
            String v = (vid == null || vid.isEmpty()) ? lastBlockedVid : vid;
            if (v != null && !v.isEmpty()) {
                r = buildDiagReport(v);
                lastDiagReport = r;
            }
        } catch (Throwable ignored) {
        }
        return r == null ? "" : r;
    }

    private String buildDiagReport(String vid) throws Exception {
        StringBuilder sb = new StringBuilder("vid=").append(vid);
        sb.append('\n').append(probeOne(vid, "baseline", false));
        sb.append('\n').append(probeOne(vid, "official_mimic", true));
        sb.append('\n').append(probeOne(vid, "no_cdid", false));
        return sb.toString();
    }

    private String probeOne(String vid, String variant, boolean official) {
        try {
            // 真实档案（本机 Build 真值），机型/系统/ABI/分辨率/ROM 一律不冒充假机型。
            LinkedHashMap<String, String> profile =
                    applyMetasecVersionProfile(com.houg.tv.net.RealProfile.playbackProfile());
            String dev = DeviceRegister.deviceId();
            if (dev != null && !dev.isEmpty()) profile.put("device_id", dev);
            String iid = DeviceRegister.installId();
            if (iid != null && !iid.isEmpty()) profile.put("iid", iid);
            String cdid = DeviceRegister.cdid();
            if (!"no_cdid".equals(variant) && !cdid.isEmpty()) profile.put("cdid", cdid);
            profile.put("device_type", PlaybackSignerV5.ascii(android.os.Build.MODEL,
                    com.houg.tv.net.RealProfile.model()));
            profile.put("device_brand", PlaybackSignerV5.ascii(android.os.Build.BRAND,
                    com.houg.tv.net.RealProfile.brand()));
            profile.put("os_version", PlaybackSignerV5.ascii(android.os.Build.VERSION.RELEASE,
                    com.houg.tv.net.RealProfile.osVersion()));
            profile.put("os_api", String.valueOf(android.os.Build.VERSION.SDK_INT));
            if (official) {
                profile.put("dragon_device_type", "pad");
                profile.put("is_android_pad_screen", "1");
                profile.put("player_so_load", "1");
                profile.put("pv_player", "74532");
                profile.put("compliance_status", "0");
            }
            byte[] body = official ? officialBody(vid) : buildV5Body(vid).toString().getBytes(UTF8);
            byte[] gz = gzip(body);
            String url = official
                    ? "https://reading.snssdk.com/novel/player/video_model/v1/"
                    : PlaybackSignerV5.base();
            PlaybackSignerV5.Request req = PlaybackSignerV5.sign(url, profile, gz);
            Request.Builder rb = new Request.Builder().url(req.url);
            for (Map.Entry<String, String> e : req.headers.entrySet()) {
                rb.header(e.getKey(), e.getValue());
            }
            String cookie = DeviceRegister.cookieHeader();
            if (!cookie.isEmpty()) rb.header("Cookie", cookie);
            rb.post(RequestBody.create(JSON_TYPE, gz));
            try (Response resp = client.newCall(rb.build()).execute()) {
                byte[] bytes = resp.body() == null ? new byte[0] : resp.body().bytes();
                String head = new String(bytes, UTF8);
                String flag = bytes.length > 0 ? "OK" : "EMPTY";
                return variant + " http=" + resp.code() + " len=" + bytes.length + " " + flag
                        + (bytes.length > 0 ? " head=" + head.substring(0, Math.min(50, head.length())).replace('\n', ' ') : "");
            }
        } catch (Throwable t) {
            return variant + " ERR " + t.getClass().getSimpleName() + ":" + t.getMessage();
        }
    }

    private static byte[] officialBody(String vid) throws Exception {
        JSONObject biz = new JSONObject();
        biz.put("detail_page_version", 0);
        biz.put("device_level", 3);
        biz.put("disable_digg_stat", false);
        biz.put("disable_video_relate_book", false);
        biz.put("from_video_id", "");
        biz.put("need_all_video_definition", true);
        biz.put("need_mp4_align", false);
        biz.put("source", 1);
        biz.put("use_os_player", false);
        biz.put("use_server_dns", false);
        biz.put("video_platform", 3);
        JSONObject body = new JSONObject();
        body.put("biz_param", biz);
        body.put("content_type", 1004);
        body.put("video_id", vid);
        return body.toString().getBytes(UTF8);
    }

    /** 官方 App 取流域名（2026-11-27 抓包样本）。 */
    private static final String OFFICIAL_PLAYBACK_URL =
            "https://reading.snssdk.com/novel/player/video_model/v1/";

    /**
     * 救援矩阵：body（我方 / 官方） × 档案（真机 / 手机 / 官方平板） × 域名（配置 / 官方）。
     * 只在上面的正常链路全失败后调用；命中即返回，并把命中组合写进日志，
     * 便于后续直接把该组合固化成主链路。
     */
    private JSONObject rescueMatrix(String vid, long deadline) {
        byte[] official = null;
        byte[] ours = null;
        try {
            official = gzip(officialBody(vid));
        } catch (Exception ignore) {
        }
        try {
            ours = gzip(buildV5Body(vid));
        } catch (Exception ignore) {
        }
        String[] urls = {v5PlayerUrl(), OFFICIAL_PLAYBACK_URL};
        int idx = 0;
        for (int bi = 0; bi < 2; bi++) {
            byte[] body = bi == 0 ? official : ours;
            if (body == null) continue;
            for (int flavor = 0; flavor <= 2; flavor++) {
                // 假设备档案关闭时 flavor=1 与 flavor=0 的档案完全相同（只差那 8 个被关掉的
                // 假字段），再跑一遍等于把同一请求重发一次。跳过它，把预算留给 flavor=2。
                if (flavor == 1
                        && !(FakeProfile.FAKE_PROFILE_ENABLED && FakeProfile.FAKE_PROFILE_RETRY_ONCE)) {
                    AppLog.INSTANCE.d(TAG, "救援矩阵跳过 flavor=1（假档案已关闭，与 flavor=0 重复）");
                    continue;
                }
                for (String u : urls) {
                    if (System.currentTimeMillis() >= deadline) {
                        AppLog.INSTANCE.d(TAG, "救援矩阵超预算，中止于组合#" + idx);
                        return null;
                    }
                    // 单个组合真实成本 = AP 列表等待（≤23.5s）+ 最多 3 个 HTTP（≤84s）。
                    // 只剩几百毫秒还开新组合纯属浪费，直接收手。
                    if (budgetExhausted(deadline, RESCUE_COMBO_MIN_MS, "rescueMatrix#" + (idx + 1))) {
                        return null;
                    }
                    idx++;
                    String combo = "#" + idx + " body=" + (bi == 0 ? "official" : "ours")
                            + " 档案=" + flavor + " 域名=" + (OFFICIAL_PLAYBACK_URL.equals(u) ? "reading" : "config");
                    try {
                        JSONObject j = playbackPostV5Once(u, body, flavor, deadline, "rescue");
                        if (j == null) {
                            AppLog.INSTANCE.d(TAG, "救援 " + combo + " -> EMPTY");
                            continue;
                        }
                        JSONObject m = extractVideoModel(j, vid);
                        if (m != null) {
                            AppLog.INSTANCE.d(TAG, "取流成功(救援矩阵) " + combo + " vid=" + vid);
                            DeviceRegister.maybeRefillBackupsAsync(client);
                            return m;
                        }
                        AppLog.INSTANCE.d(TAG, "救援 " + combo + " -> NO_MODEL");
                    } catch (Exception e) {
                        AppLog.INSTANCE.d(TAG, "救援 " + combo + " -> ERR " + e.getMessage());
                    }
                    sleepQuiet(120L);
                }
            }
        }
        return null;
    }

    /**
     * 签名参数自愈（2026-12-05）。
     *
     * <p>背景：服务端会随官方发版收紧签名内部字段（12-04 的 medusa field21
     * configMask 312→369）。收紧后的表现与「设备身份被判废」完全一致——每次取流
     * 都是 200 空 body、无异常。区别在于：身份问题换域名/换身份都救不回来，而
     * 签名参数问题只要把值改对就立刻恢复。
     *
     * <p>做法：以当前值为中心小范围试探（邻域 + 历史值），每个候选用当前签名链
     * 重签一次、发一次取流；命中非空模型即采纳并落盘，供下次冷启动使用。整个过程
     * 只在「全空 body 且无网络级异常」时触发，且总请求数有上限，不会打爆服务端。
     *
     * @return 命中时返回可用模型，否则 null（并把 field21 还原成原值）
     */
    private JSONObject signatureSelfHeal(String vid) {
        final int original = SignConfig.field21();
        int[] candidates = SignConfig.healCandidates();
        String url = v5PlayerUrl();
        // P0（retry-budget-audit.md）：自愈现在排在 v1/legacy/救援之后，自带预算再收窄到
        // 3s 硬上限——修前 12s 排在 v1 之前，必然把 25s 总预算吃光，且盲试 field21 18 次。
        final long healBudget = Math.min(SELF_HEAL_BUDGET_MS, HG_SELFHEAL_MAX_MS);
        final long healDeadline = System.currentTimeMillis() + healBudget;
        AppLog.INSTANCE.e(TAG, "HG_BUDGET 签名自愈开始 | 当前 field21=" + original
                + " | 候选 " + candidates.length + " 个 | 预算 " + healBudget + "ms", null);
        int probed = 0;
        for (int candidate : candidates) {
            if (candidate == original) continue;
            if (probed >= SignConfig.HEAL_MAX_PROBES) break;
            if (budgetExhausted(healDeadline, SELF_HEAL_CANDIDATE_MIN_MS, "signatureSelfHeal")) {
                AppLog.INSTANCE.e(TAG, "HG_BUDGET 签名自愈提前结束 | 已探测 " + probed + "/"
                        + candidates.length + " 个 | 剩余=" + budgetLeft(healDeadline) + "ms", null);
                break;
            }
            if (!SignConfig.setField21(candidate)) continue;
            probed++;
            try {
                byte[] body = gzip(buildV5Body(vid));
                JSONObject json = playbackPostV5Once(url, body, 0, healDeadline, "rescue");
                JSONObject model = extractVideoModel(json, vid);
                if (model != null) {
                    SignConfig.persist(candidate);
                    AppLog.INSTANCE.e(TAG, "HG_BUDGET 签名自愈成功 | field21 " + original
                            + " -> " + candidate + " | 已落盘", null);
                    return model;
                }
            } catch (HgBudgetSkipException b) {
                // 预算不足不再当作「候选失败」继续烧 sleep，直接收敛。
                AppLog.INSTANCE.e(TAG, "HG_BUDGET 签名自愈预算不足，提前结束 | 已探测 " + probed, null);
                break;
            } catch (Exception ignore) {
                // 单个候选失败（网络/解析）不影响后续候选
            }
            sleepQuiet(80L);
        }
        SignConfig.setField21(original);
        AppLog.INSTANCE.e(TAG, "HG_BUDGET 签名自愈未命中 | 已还原 field21=" + original
                + " | 探测 " + probed + " 个", null);
        return null;
    }

    private JSONObject playbackPostV5(String url, byte[] gzipPayload) throws Exception {
        return playbackPostV5Once(url, gzipPayload, 0,
                System.currentTimeMillis() + APP_CHANNEL_BUDGET_MS, "v5");
    }

    private JSONObject playbackPostV5(String url, byte[] gzipPayload, boolean spoof) throws Exception {
        return playbackPostV5Once(url, gzipPayload, spoof ? 1 : 0,
                System.currentTimeMillis() + APP_CHANNEL_BUDGET_MS, "v5");
    }

    /**
     * @param flavor 0=本机真机档案；1=标准手机档案（Redmi 25053RT47C）；
     *               2=官方抓包档案（平板/合规字段，与 2026-11-27 抓包样本同源）。
     */
    /**
     * v5 播放器签名通道：优先走 metasec 原生栈（官方 libmetasec_ml.so + 官方 dex，
     * 六头现场产出），不可用或空体时回退 {@link SignerChain}（自研 → 签名 dex → so）。
     *
     * <p>返回 null 表示「HTTP 200 + 空 body」（网关静默丢弃，业务层没执行）。
     */
    private JSONObject playbackPostV5(String url, byte[] gzipPayload, int flavor) throws Exception {
        return playbackPostV5Once(url, gzipPayload, flavor,
                System.currentTimeMillis() + APP_CHANNEL_BUDGET_MS, "v5");
    }

    /**
     * 兼容入口（fix/detail-param 的详情端点探测在用）：4 参 → 单发 v5 路由。
     *
     * <p>并入 feat/applog-enrich 后主路径统一成 {@link #playbackPostV5Once}（带 route 归因），
     * 这里保留原 4 参签名，预算交给调用方、AP 列表探测按主路径默认档。
     */
    private JSONObject playbackPostV5(String url, byte[] gzipPayload, int flavor, long deadline)
            throws Exception {
        return playbackPostV5Once(url, gzipPayload, flavor, deadline, "v5",
                HG_APLIST_FAST_PROBE ? HG_APLIST_PROBE_MS : METASEC_APLIST_MAX_WAIT_MS);
    }

    /**
     * @param deadline 调用方（fetchVideoModel）的整条 App 通道总预算截止时刻。
     *                 metasec 的 AP 列表等待必须受它约束，否则「等就绪」会把预算吃光。
     *
     * @param route 归因用路由标记：v5（主路径）/ v1（兜底）/ rescue（自愈）
     *
     * <p>这是<b>单发</b>实现（签名 → 发送 → 单次换栈兜底），不含空体重试；
     * 空体 48 次重试见 {@link #playbackPostV5RetryEmpty}。
     */
    private JSONObject playbackPostV5Once(String url, byte[] gzipPayload, int flavor, long deadline,
                                          String route) throws Exception {
        return playbackPostV5Once(url, gzipPayload, flavor, deadline, route,
                HG_APLIST_FAST_PROBE ? HG_APLIST_PROBE_MS : METASEC_APLIST_MAX_WAIT_MS, false);
    }

    /**
     * @param aplistProbeMs 空体后快速探测 AP 列表的上限（0 = 不探测直接继续）。
     *                      空体重试层只在第 1 轮给预算：AP 列表一旦 false，再等也不会变 true，
     *                      每轮都付 1.5s 会把 45s 预算吃空。
     * @param route         归因用路由标记：v5 / v1 / rescue
     */
    private JSONObject playbackPostV5Once(String url, byte[] gzipPayload, int flavor, long deadline,
                                          String route, long aplistProbeMs) throws Exception {
        return playbackPostV5Once(url, gzipPayload, flavor, deadline, route, aplistProbeMs,
                false, false);
    }

    private JSONObject playbackPostV5Once(String url, byte[] gzipPayload, int flavor, long deadline,
                                          String route, long aplistProbeMs, boolean selfSignLast)
            throws Exception {
        return playbackPostV5Once(url, gzipPayload, flavor, deadline, route, aplistProbeMs,
                selfSignLast, false);
    }

    /**
     * @param selfSignLast  空体时是否在内部换栈重打 v5（HG_V5_SELF_SIGN_LAST，整个 fetch 只打 1 次）
     * @param deferFallback P0（retry-budget-audit.md）：true = 空体时不在内部换栈重打，而是把
     *                      「自研链重打现场」挂进 {@link #HG_DEFERRED_V5}，由 fetchVideoModel
     *                      在 v1/legacy 之后最多补发 1 次；这样同一个 v5 URL 不会再被反复烧请求。
     */
    private JSONObject playbackPostV5Once(String url, byte[] gzipPayload, int flavor, long deadline,
                                          String route, long aplistProbeMs,
                                          boolean selfSignLast, boolean deferFallback)
            throws Exception {
        // query 档案与「本机已注册身份」同源：机型/系统/ABI/分辨率/ROM 一律取本机 Build 真值
        // （RealProfile），不再冒充 Redmi 假档案——那组值已收进 FakeProfile 且默认关闭。
        // 优先走 HGTV 1.3.9.3 dex 的原生签名栈（medusa 状态机/field 16/21/22/24
        // 自研无法完整还原，线上 2.2.2 实测自研版仍 200 空 body）；dex 加载失败
        // （老机型 odex 出错）才回退自研 PlaybackSignerV5。
        // query 档案与「本机已注册身份」同源（机型/系统/ABI/分辨率/ROM），v5 与 legacy 共用这一份。
        LinkedHashMap<String, String> profile = buildPlaybackQuery(route, flavor);

        String finalUrl = url;
        LinkedHashMap<String, String> headers;
        byte[] body = gzipPayload;
        // ★ 2026-12-05 取流打通的关键三步（顺序不能改）：
        // ① query 必须补齐官方那 5 个 SDK 注入参数（is_64_runtime/is_64_device/
        //    is_x86_device/rom_version/klink_egdi），缺它们的请求被网关静默丢成
        //    200 空体，业务层根本不执行；
        // ② klink_egdi 必须与本次 did 配对（注册响应下发的那一份），写死官方样例值
        //    配自注册 did 一律空体；
        // ③ 「签什么就发什么」——常规头先备齐再整份拿去签，签完不许再 putAll 覆盖，
        //    否则签名集合 ≠ 发送集合，同样是静默 200 空体。
        // 先把 withDeviceQuery 追加的两项并回 profile，保证后续自研回退也签同一份完整 query
        // （rom_version / klink_egdi），且自研 sign() 只会拼一次 '?' + query + _rticket。
        // ★ query 三件套（is_64_* / rom_version / klink_egdi）合并 + metasec 版本档案：
        // 统一走 buildPlaybackUrl，让 legacy 兜底拿到与 v5 完全同一套拼参。
        String msUrl = buildPlaybackUrl(url, profile);
        LinkedHashMap<String, String> msBase = msRegularHeaders(gzipPayload);
        // Cookie 也放进送签头集合：native 头块绑定的 Cookie 与 OkHttp 实发完全一致。
        String v5Cookie = DeviceRegister.cookieHeader();
        if (!v5Cookie.isEmpty()) msBase.put("Cookie", v5Cookie);
        Map<String, String> msHeaders = null;
        // 32 位包 / 未注入 dex 的包里 metasec 结构性不可用：直接跳过，别去 init 再等
        // 25 秒——那正好等于整个 APP_CHANNEL_BUDGET_MS，会把预算全烧在等待上。
        // ★ 2026-12-29 AP 列表闸门：这个标志以前只在 crashTrace 里打印、不参与决策，于是
        // 「签名器未就绪」被当成「可以首发 metasec」——见 HG_APLIST_BUILTIN_FIRST 的注释。
        // ★ 2026-12-30 跨进程观测（fix/aplist-ready）：init/sign 只跑在 :signer，主进程的
        // apListReady 字段结构性恒 false。isApListReady() 现在会回落读子进程写的
        // files/.msdata/ap_ready（10 分钟保鲜），apListReadySrc() 只标注来源 proc/file/none。
        // 纯读盘、不 bind、不等待，取流预算一毫秒都不占。
        boolean hgApListReady = com.houg.tv.sign.metasec.MetasecSigner.isApListReady();
        String hgApListSrc = com.houg.tv.sign.metasec.MetasecSigner.apListReadySrc();
        crashTrace("metasec sign 前 supported=" + com.houg.tv.sign.metasec.MetasecSigner.supported()
                + " ready=" + com.houg.tv.sign.metasec.MetasecSigner.ready()
                + " apListReady=" + hgApListReady + " src=" + hgApListSrc);
        // 「是否首选 metasec」与「是否等 AP」解耦：未就绪就直接用 builtin 发这一枪，
        // 取流预算里一毫秒都不等；等待逻辑（waitApListAndResign*）原样保留，只服务
        // 「确实发过 metasec」的空体路径。开关关掉即逐字节回到旧顺序。
        boolean apListBuiltinFirst = HG_APLIST_BUILTIN_FIRST && !hgApListReady;
        if (com.houg.tv.sign.metasec.MetasecSigner.supported()
                && !com.houg.tv.sign.metasec.MetasecSigner.signDisabled()
                && !apListBuiltinFirst) {
            try {
                // ★ 治容器（docs/qa/32bit/pairs5-rootcause.md §4.2）：bind :signer 之前先把
                // settings 容器「补齐 + 校正」。native 只读本进程启动那一刻的 SharedPreferences
                // 快照，顺序错了后面所有签名头都白签；安装器若发生 repair，MetasecIso 会先把
                // 已在跑的旧 :signer 请退出再 bind，保证新进程读到的是校正后的容器。
                com.houg.tv.sign.metasec.MetasecSettingsInstaller.install(
                        com.houg.tv.App.INSTANCE.getInstance());
                // init 与 sign 全部关到 :signer 独立进程里跑（见 MetasecIso）：线上 32 位机型
                // 在这段 native 里 SIGSEGV，主进程的 try/catch 与 UncaughtExceptionHandler
                // 都拦不住，只能让崩溃发生在另一个进程里，主界面与播放器不受影响。
                long isoBudget = Math.min(ISO_SIGN_MAX_MS,
                        deadline - System.currentTimeMillis() - SINGLE_SEND_MIN_MS - 1200L);
                isoBudget = Math.max(1500L, isoBudget);
                crashTrace("metasec iso sign 开始 budget=" + isoBudget + "ms");
                com.houg.tv.sign.metasec.MetasecIso.Res iso =
                        com.houg.tv.sign.metasec.MetasecIso.sign(
                                com.houg.tv.App.INSTANCE.getInstance(),
                                msUrl, msBase, gzipPayload, isoBudget, "v5-sign");
                if (iso != null && iso.signed()) msHeaders = iso.headers;
                crashTrace("metasec iso sign 返回 signed=" + (iso != null && iso.signed())
                        + " alive=" + (iso == null ? "null" : String.valueOf(iso.alive)));
            } catch (Throwable t) {
                AppLog.INSTANCE.e(TAG, "PLAYBACK-V5 metasec iso sign 异常", t);
            }
        } else {
            AppLog.INSTANCE.d(TAG, apListBuiltinFirst
                    ? "PLAYBACK-V5 apListReady=false，本次首发跳过 metasec（路线见 HgApList 行）"
                    : "PLAYBACK-V5 metasec 本包不可用（无 dex/so 或本机已停用），走自研签名链");
        }
        boolean msSigned = hasHeaderIgnoreCase(msHeaders, "X-Medusa")
                && hasHeaderIgnoreCase(msHeaders, "X-Helios")
                && hasHeaderIgnoreCase(msHeaders, "X-Gorgon");
        // 签名完成的一行式足迹：pairs/abi32/gate 三项决定后面走 metasec 还是自研链。
        crashTrace("签名完成 msSigned=" + msSigned
                + " pairs=" + (msHeaders == null ? 0 : msHeaders.size())
                + " abi32=" + com.houg.tv.sign.metasec.MetasecSigner.is32bitAbi()
                + " gate=" + (com.houg.tv.sign.metasec.MetasecSigner.PAIRS_GATE_ABI_AWARE
                        ? "abi-aware" : "6hdr-strict"));
        // ★ 缺头定名 + 一次性重签（docs/qa/32bit/pairs5-rootcause.md §4.3）：
        // 线上日志里没有一行打印过「到底缺了哪个头」，只能靠 headers=20/pairs=5 的计数猜。
        // 这里把缺失头名变成事实（只列头名，不含任何签名值），并在同一次播放里补签一次：
        // 故意只补一次——补不到就交给下面既有的 pairs6 闸门/空体重取/回退链，
        // 绝不在这里循环重签（根因报告 §4.1：等 AP 列表 17.5s 仍 ready=false 那套已知无效）。
        boolean missingResignDone = false;
        if (msHeaders != null && !msHeaders.isEmpty()) {
            String msMissing = missingSecHeaders(msHeaders);
            if (!msMissing.isEmpty()) {
                AppLog.INSTANCE.d(TAG, "HgSigner missing=" + msMissing
                        + " pairs=" + msHeaders.size() + " stage=v5-sign");
            }
            if (!msMissing.isEmpty() && msHeaders.size() < PAIRS6_MIN_PAIRS) {
                missingResignDone = true;
                Map<String, String> oneShot = metasecResign6(msUrl, msBase, gzipPayload, deadline,
                        "v5-missing-once", 1);
                if (isMetasecSigned(oneShot)) {
                    msHeaders = oneShot;
                    msSigned = true;
                    String stillMissing = missingSecHeaders(oneShot);
                    AppLog.INSTANCE.d(TAG, "HgSigner resign once missing=" + stillMissing
                            + " pairs=" + oneShot.size()
                            + (stillMissing.isEmpty() ? "" : " 仍缺头，交既有闸门/回退链"));
                } else {
                    AppLog.INSTANCE.d(TAG, "HgSigner resign once 未拿到 metasec 三件套，交回退链");
                }
            }
        }
        // 归因用的档案标签（HgReq profile 列，与 HgEnv 对齐）
        String hgProfile = hgProfileLabel(flavor);
        // ★ 发送前的签名头对数闸门（PAIRS6_GUARD_ENABLED）：pairs=5（20 头）的请求在 17 份
        // 真机日志里 181/181 全是 HTTP 200 + len=0，发出去等于白打一次，还会把后续
        // 「等 AP 列表 → 重签 → 回退自研」的预算一起烧掉（用户侧就是转圈 20s+ 然后失败）。
        // 这里先按 400ms 间隔重取最多 3 次（总窗口 ≤3s），仍不足才降级发送。
        // 2026-12-29 46 份云日志复核：pairs=5 的 800 次里 798 次空体，门槛不按 ABI 放宽。
        if (PAIRS6_GUARD_ENABLED && msSigned && !missingResignDone) {
            String deficient = pairs6Deficiency(msHeaders);
            if (!deficient.isEmpty()) {
                AppLog.INSTANCE.d(TAG, "HgPairs insufficient pairs=" + msHeaders.size()
                        + " reason=" + deficient + " stage=presend action=resign");
                Map<String, String> refill = metasecResign6(msUrl, msBase, gzipPayload, deadline,
                        "v5-pairs6", PAIRS6_RESIGN_TRIES);
                if (isMetasecSigned(refill)) {
                    msHeaders = refill;
                    msSigned = true;
                }
                String after = pairs6Deficiency(msHeaders);
                if (after.isEmpty()) {
                    AppLog.INSTANCE.d(TAG, "HgPairs refilled pairs=" + msHeaders.size()
                            + " stage=presend action=send");
                } else {
                    AppLog.INSTANCE.d(TAG, "HgPairs insufficient pairs=" + msHeaders.size()
                            + " reason=" + after + " stage=presend action=degraded-send");
                }
            }
        }
        // 记下「实际发出去的那份安全头」：空体后要用它判断这次是不是 pairs<6 的 metasec 结果。
        final Map<String, String> sentSecHeaders = msSigned ? msHeaders : null;
        if (msSigned) {
            finalUrl = msUrl;
            headers = mergeHeadersKeepFirst(msHeaders, msBase);
            if (!HG_REQ_SUMMARY) {
                AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 signer=metasec headers=" + headers.size()
                        + " pairs=" + msHeaders.size()
                        + " gorgonShape=" + gorgonShape(headers)
                        + " missing=" + missingSecHeaders(headers)
                        + " boundDid=" + com.houg.tv.sign.metasec.MetasecSigner.boundDid()
                        + " urlDid=" + profile.get("device_id"));
            }
        } else {
            // 回退可插拔签名链：自研 → 官方 dex → 官方 so（材料缺失自动回退）
            PlaybackSignerV5.Request req = com.houg.tv.sign.SignerChain.sign(url, profile, gzipPayload);
            finalUrl = req.url;
            headers = req.headers;
            String med = req.headers.get("x-medusa");
            if (!HG_REQ_SUMMARY) {
                AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 signer=" + com.houg.tv.sign.SignerChain.activeBackend()
                        + " (metasec 不可用) medusaLen=" + (med == null ? 0 : med.length()));
                AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 gorgonShape=" + gorgonShape(headers)
                        + " missing=" + missingSecHeaders(headers)
                        + " stub=" + headerValueIgnoreCase(headers, "x-ss-stub"));
            }
        }
        // 归因口径：signer/pairs 取实际发出的那套头（只数个数，不输出内容）
        String hgSigner = hgSignerLabel(headers, msSigned);
        int hgPairs = msSigned ? msHeaders.size() : hgSigPairs(headers);
        // 本条的路线归因（可 grep 的 HgApList 前缀）：ready/src 说明这次凭什么决定
        // 「首选 metasec」还是「首发直接 builtin」，后几项是同一时刻的路线/头数/子进程状态。
        // 一律落一行（不再只在 builtin-first 时打）：开关语义是否正确，全靠这行对时序。
        String hgApListLine = "HgApList ready=" + hgApListReady
                + " src=" + hgApListSrc
                + (apListBuiltinFirst ? " -> builtin" : " -> metasec")
                + " vc=" + com.houg.tv.BuildConfig.VERSION_CODE
                + " abi=" + com.houg.tv.BuildConfig.ABI_TARGET
                + " pairs=" + hgPairs
                + " route=" + route
                + " signer=" + hgSigner
                + " isoApListReady=" + com.houg.tv.sign.metasec.MetasecIso.apListReady();
        AppLog.INSTANCE.d(TAG, hgApListLine);
        crashTrace(hgApListLine);
        // 首发的两种失败形态分开记：空体（first == null）与业务码（V5BizException）。
        // P0 计数修正：预算不足 = 请求没发出去，抛专用异常由上层计 skipped_budget，绝不能算空体。
        if (budgetExhausted(deadline, SINGLE_SEND_MIN_MS, "v5Send(首发)")) {
            throw new HgBudgetSkipException("v5Send(首发) url=" + withoutQuery(url));
        }
        JSONObject first = null;
        V5BizException firstBiz = null;
        try {
            crashTrace("v5 首发请求发出");
            first = playbackV5Send(finalUrl, headers, body, route, hgSigner, hgProfile, hgPairs, deadline);
            crashTrace("v5 首发返回 body=" + (first == null ? "null" : first.length()));
        } catch (V5BizException e) {
            // 业务码不再直接穿透：先判它是不是「签名/风控类」。
            // 参数类（100001 ParamInvalid 等）说明网关已放行、业务层已执行过，
            // 换签名栈只会再拿一次同样的码，白烧一次请求还多记一次风控。
            if (!isSignatureBizCode(e.bizCode)) {
                throw e;
            }
            firstBiz = e;
        }
        // ★ 空体自曝 + 一次「真实 ABI」受控重试（32 位诊断，见 docs/qa/32bit/fix32-empty.md）。
        // 「取不到流」现场分不清是签名被拒、身份被拒还是版本/ABI 被拒：本次调用的**第一次**
        // 空体先打一行可 grep 的 HgEmptyBody，随后按条件再做一次真实 ABI 重发。
        if (EMPTY_BODY_DIAG_ENABLED && first == null && firstBiz == null) {
            String signSrc = msSigned ? "metasec" : com.houg.tv.sign.SignerChain.activeBackend();
            logEmptyBodyOnce(signSrc, profile);
            if (!msSigned) {
                // 自研链（非 metasec）：把「为什么不是 metasec」也记一行，复用 SignerChain 已有状态。
                // builtin-first 时 metasec 其实是可用的，只是 AP 列表未就绪被闸门挡下——
                // 别让这行写成 metasec-unsupported，否则云日志里「闸门」和「结构不可用」分不开。
                AppLog.INSTANCE.d(TAG, "HgSignChain fallback=" + (apListBuiltinFirst
                        ? "metasec-aplist-not-ready" : signFallbackReason()));
            }
            // P0：defer 模式下不在同一 URL 上再发「真实 ABI」受控重试——空体后统一先走 v1/legacy。
            if (!deferFallback) {
                JSONObject byRealAbi = retryWithRealHostAbi(url, msUrl, msBase, profile, body,
                        msSigned, deadline);
                if (byRealAbi != null) {
                    return byRealAbi;
                }
            }
        }
        // 空体兜底顺序（2026-12-05 实测）：
        // ① metasec 刚启动时 AP 列表还没采集完，Medusa 偏短可能被裁空 —— 等一次采集完成
        //    再重签重发；业务码回退不走这一步（码已经证明请求过了闸门，AP 列表补全不会把
        //    100/110 变成 0）。
        // ② 仍空体 / 签名类业务码 → 换自研链重打一次，新栈不能让用户倒退。
        // 2026-12-29：① 的等待不再串行阻塞（见 AP_WAIT_NOBLOCK 的字段注释）。旧逻辑在
        // 「AP 永远不就绪」的机型上每个空体路由白等 ≈21s，把 25s 总预算吃光；现在只短等
        // AP_WAIT_NOBLOCK_MAX_MS 就放行，等不到立刻去走 ②，两条路径互相独立：
        // false 时逐字节走 waitApListAndResignLegacy（旧逻辑原样保留）。
        if (!deferFallback && first == null && firstBiz == null && msSigned
                && com.houg.tv.sign.metasec.MetasecSigner.supported()
                && !com.houg.tv.sign.metasec.MetasecSigner.signDisabled()
                && !com.houg.tv.sign.metasec.MetasecIso.apListReady()) {
            JSONObject viaApList = AP_WAIT_NOBLOCK
                    ? waitApListAndResignNoBlock(deadline, msUrl, msBase, body)
                    : waitApListAndResignLegacy(deadline, msUrl, msBase, body);
            if (viaApList != null) {
                return viaApList;
            }
        }
        // ★ pairs<6 的空体不立刻回退自研（PAIRS6_REFETCH_BEFORE_FALLBACK）：已知 5 对头必空体，
        // 直接换栈等于再白打一次，还把「签名源没修好」掩盖成「自研链也不行」。先重取 metasec
        // 6 对头重发同一 msUrl/同一 body（不改 URL、不改身份），自研链只作最后一步。
        if (!deferFallback && PAIRS6_REFETCH_BEFORE_FALLBACK && first == null && firstBiz == null
                && sentSecHeaders != null && !pairs6Deficiency(sentSecHeaders).isEmpty()) {
            AppLog.INSTANCE.d(TAG, "HgPairs 空体且 pairs<6，先重取 metasec 6 对头再发 pairs="
                    + sentSecHeaders.size());
            Map<String, String> refill = metasecResign6(msUrl, msBase, gzipPayload, deadline,
                    "v5-pairs6-retry", PAIRS6_RESIGN_TRIES);
            if (!isMetasecSigned(refill)) {
                AppLog.INSTANCE.d(TAG, "HgPairs 重取未拿到 metasec 三件套，转自研链兜底");
            } else if (budgetExhausted(deadline, SINGLE_SEND_MIN_MS, "v5Send(pairs6 重签重发)")) {
                AppLog.INSTANCE.d(TAG, "HgPairs 重取到 pairs=" + refill.size()
                        + " 但预算不足，转自研链兜底");
            } else {
                LinkedHashMap<String, String> h6 = mergeHeadersKeepFirst(refill, msBase);
                try {
                    JSONObject again = playbackV5Send(msUrl, h6, body);
                    if (again != null) {
                        AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 pairs6 重签重发成功 pairs="
                                + refill.size());
                        return again;
                    }
                    AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 pairs6 重签重发仍空 body pairs="
                            + refill.size());
                } catch (V5BizException be) {
                    // 业务码同样交给下面的自研链兜底：不在这里再做第二次换栈判定。
                    AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 pairs6 重签重发业务码 " + be.bizCode
                            + "（签名类），转自研链兜底");
                } catch (Exception e) {
                    AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 pairs6 重签重发异常 " + e.getMessage());
                }
            }
        }
        // 换栈回退只允许一次：本方法内只有这一处换签名栈重发，
        // 分支内部不再递归、也不在回退失败后再回退第二次。
        // selfSignLast=true（主取流路径）时这一步不在这里做：挪到本轮 v1 之后（playbackPostV5SelfSign）。
        if (!selfSignLast && msSigned && (first == null || firstBiz != null)) {
            AppLog.INSTANCE.d(TAG, firstBiz != null
                    ? "PLAYBACK-V5 metasec 业务码 " + firstBiz.bizCode + "（签名类），回退自研签名链重试"
                    : "PLAYBACK-V5 metasec 空 body，回退自研签名链重试");
            try {
                PlaybackSignerV5.Request alt =
                        com.houg.tv.sign.SignerChain.sign(url, profile, gzipPayload);
                // 自研链（PlaybackSignerV5）签的是 alt.url（= url?profile+_rticket，
                // profile 已含 rom_version/klink_egdi），头表用它自己产出的 alt.headers 原样发送：
                // 不混入 msBase（不同 UA / x-ss-req-ticket / x-reading-request / passport-sdk-version），
                // 避免「签一套、发另一套」。
                if (alt.url == null || alt.url.isEmpty()) {
                    if (firstBiz != null) throw firstBiz;
                    return null;
                }
                LinkedHashMap<String, String> altHeaders = new LinkedHashMap<>(alt.headers);
                if (deferFallback) {
                    // P0：不在本方法里立刻重打（修前就是这里把同一 v5 请求打到 13~14 次）。
                    // 只挂起现场，等 fetchVideoModel 走完 v1/legacy 后再最多发 1 次。
                    if (firstBiz != null) throw firstBiz;
                    HgDeferredV5 d = new HgDeferredV5();
                    d.url = alt.url;
                    d.headers = altHeaders;
                    d.body = body;
                    d.deadline = deadline;
                    HG_DEFERRED_V5.set(d);
                    AppLog.INSTANCE.d(TAG, "HG_BUDGET 空体挂起自研链重打（v1/legacy 之后最多 1 次） signer="
                            + com.houg.tv.sign.SignerChain.activeBackend());
                    return null;
                }
                if (budgetExhausted(deadline, SINGLE_SEND_MIN_MS, "v5Send(自研链重打)")) {
                    throw new HgBudgetSkipException("v5Send(自研链重打)");
                }
                JSONObject second = playbackV5Send(alt.url, altHeaders, body, route,
                        hgSignerLabel(altHeaders, false), hgProfile, hgSigPairs(altHeaders), deadline);
                if (second != null) {
                    AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 回退成功 signer="
                            + com.houg.tv.sign.SignerChain.activeBackend()
                            + (firstBiz != null ? " 起因=业务码" + firstBiz.bizCode : " 起因=空body"));
                    return second;
                }
                AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 回退仍空 body signer="
                        + com.houg.tv.sign.SignerChain.activeBackend());

            } catch (Exception e) {
                AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 回退异常 " + e.getMessage());
                if (firstBiz != null) {
                    throw firstBiz;
                }
                throw e;
            }
        }
        if (firstBiz != null) {
            throw firstBiz;
        }
        return first;
    }

    // 取流 query 档案：v5 与 legacy 共用（route 只影响 ABI 声明三项）。
    // route=legacy 时无条件补 is_64_runtime / is_64_device / is_x86_device。
    private LinkedHashMap<String, String> buildPlaybackQuery(String route, int flavor) {
        LinkedHashMap<String, String> profile =
                applyMetasecVersionProfile(com.houg.tv.net.RealProfile.playbackProfile());
        String dev = DeviceRegister.deviceId();
        String iid = DeviceRegister.installId();
        if (dev != null && !dev.trim().isEmpty()) profile.put("device_id", dev.trim());
        if (iid != null && !iid.trim().isEmpty()) profile.put("iid", iid.trim());
        // HGTV 的业务 query 白名单包含 cdid（客户端设备 UUID）：注册时上报、
        // 之后每个业务请求都带，缺它会被网关判成「不完整设备」直接 200 空体。
        String cdid = DeviceRegister.cdid();
        if (!cdid.isEmpty()) profile.put("cdid", cdid);
        if (DeviceProfile.UNIFY_PROFILE) {
            // 统一画像：机型/品牌/系统/API/分辨率/dpi/ROM 与内容接口、注册接口用同一份
            // DeviceProfile（单一来源：本机真实 Build），不再各接口自己拼一套。
            DeviceProfile.get().putMap(profile);
            DeviceProfile.get().logOnce("video_model");
        } else {
            profile.put("device_type", PlaybackSignerV5.ascii(android.os.Build.MODEL, "25053RT47C"));
            profile.put("device_brand", PlaybackSignerV5.ascii(android.os.Build.BRAND, "Redmi"));
            profile.put("os_version", PlaybackSignerV5.ascii(android.os.Build.VERSION.RELEASE, "16"));
            profile.put("os_api", String.valueOf(android.os.Build.VERSION.SDK_INT));
            String display = android.os.Build.DISPLAY == null ? "" : android.os.Build.DISPLAY.trim();
            profile.put("rom_version", display.toLowerCase(Locale.US).contains("release-keys")
                    ? display : display + " release-keys");
            try {
                android.util.DisplayMetrics dm = android.content.res.Resources.getSystem().getDisplayMetrics();
                int w = dm.widthPixels, h = dm.heightPixels;
                profile.put("resolution", Math.max(w, h) + "*" + Math.min(w, h));
                profile.put("dpi", String.valueOf(dm.densityDpi));
            } catch (Throwable ignore) {
            }
        }
        // 取流播放器 query 的 host_abi 对齐 HGTV/官方播放器上报：恒 arm64-v8a（变体 0）。
        // 线上纯 32 位电视日志（2.2.4/2.4.1.0）证明 host_abi=armeabi-v7a 全空体，
        // host_abi=arm64-v8a（且不带 is_64_*）才出流；c6bccaf 改回本机 armeabi-v7a 是反向恶化。
        // 这是播放器协议的 ABI 声明，不是注册身份，故不受 FAKE_PROFILE_ENABLED 管辖；
        // [exp/abi-consistency] 由 AbiExp 统一：变体 0（默认）→ arm64-v8a 且不发 is_64_*。
        profile.put("host_abi", AbiExp.hostAbi());
        AbiExp.applyIs64(profile);
        // [fix/is64-params] 变体 0 下 AbiExp 不发 is_64_*，32 位取流按实测（46 份日志：
        // 带三参数 6.50% 出流 / 不带 0.63%）单独补，开关 HG_IS64_PARAMS。
        Is64Params.apply(profile);
        if (flavor == 1) {
            // 自愈档案（原 12-02 对拍 spoof_redmi 变体）：默认关闭。
            // 只有 FakeProfile.FAKE_PROFILE_ENABLED && FAKE_PROFILE_RETRY_ONCE 同时为 true
            // 才整组写入；关着时 javac 按常量 false 折叠掉整段，32 位包里不存在这条路径。
            if (FakeProfile.FAKE_PROFILE_ENABLED && FakeProfile.FAKE_PROFILE_RETRY_ONCE) {
                FakeProfile.applyTo(profile);
                // 同一实验开关：自愈档案也必须跟随变体，否则四个变体混了两种 ABI。
                profile.put("host_abi", AbiExp.hostAbi());
                AbiExp.applyIs64(profile);
                Is64Params.apply(profile);
                // ★ 合并 fix/real-device-fields：整组硬件字段覆写只在回滚态
                //   （TRUE_DEVICE_FIELDS_ALWAYS=false）保留。开关打开后本分支不再碰
                //   device_type/brand/os_version/os_api/resolution/dpi/rom_version ——
                //   FakeProfile.applyTo 之后由 RealDeviceFields.stamp 用真机值覆盖。
                if (!com.houg.tv.sign.RealDeviceFields.TRUE_DEVICE_FIELDS_ALWAYS) {
                    // spoof_redmi 变体（12-02 对拍里唯一稳定拿到 body 的档案）
                    profile.put("device_type", "25053RT47C");
                    profile.put("device_brand", "Redmi");
                    profile.put("os_version", "16");
                    profile.put("os_api", "36");
                    profile.put("resolution", "1280*2772");
                    profile.put("dpi", "520");
                    profile.put("rom_version", "25053RT47C_16.0.3.0 release-keys");
                }
                AppLog.INSTANCE.d(TAG, "[PLAYBACK-V5] flavor=1 自愈档案已启用（FAKE_PROFILE_ENABLED=true）");
            } else {
                AppLog.INSTANCE.d(TAG, "[PLAYBACK-V5] flavor=1 自愈档案已关闭，保持本机真实档案");
            }
        } else if (flavor == 2) {
            // 官方抓包档案：2026-11-27 从官方 7.4.5.32 抓到的 query 里独有的几个字段。
            profile.put("dragon_device_type", "pad");
            profile.put("is_android_pad_screen", "1");
            profile.put("player_so_load", "1");
            // pv_player 必须等于 version_code（修复前这里写死官方抓包的 74532，而 query 是 74932，
            // 同一个请求内版本字段就自相矛盾，属本次统一要消灭的那一类）。
            if (!DeviceProfile.UNIFY_PROFILE) profile.put("pv_player", "74532");
            profile.put("compliance_status", "0");
            profile.put("need_personal_recommend", "1");
        }

        // 出门前的最后一道闸：硬件字段一律用真机值覆盖档案，并打一行 HgIdent。
        // 放在 flavor 分支之后，保证任何自愈/镜像变体都盖不掉真机值（只覆盖档案里
        // 已有的键，不新增 query 参数，协议面与合并前一致）。
        com.houg.tv.sign.RealDeviceFields.stamp(profile,
                flavor == 1
                        ? (com.houg.tv.sign.RealDeviceFields.TRUE_DEVICE_FIELDS_ALWAYS
                        ? "mixed" : "fake")
                        : "real");

        if ("legacy".equals(route)) {
            // 46 份日志：携带 is_64_runtime / is_64_device / is_x86_device 的请求成功率 6.5%，不带 0.63%。
            // 变体 0 下 AbiExp.applyIs64 是空操作，这里按本机真实能力直接补。
            profile.put("is_64_runtime", AbiExp.is64Process() ? "1" : "0");
            profile.put("is_64_device", AbiExp.deviceSupports64() ? "1" : "0");
            profile.put("is_x86_device", AbiExp.isX86Primary() ? "1" : "0");
            AppLog.INSTANCE.d(TAG, "HG_LEGACY query abi is64rt=" + profile.get("is_64_runtime")
                    + " is64dev=" + profile.get("is_64_device") + " x86=" + profile.get("is_x86_device"));
            AppLog.INSTANCE.d(TAG, "HG_LEGACY query keys cdid=" + (profile.get("cdid") != null)
                    + " rom_version=" + (profile.get("rom_version") != null));
        }
        return profile;
    }

    // 取流 query 的 URL 合并：先 withDeviceQuery 补 rom_version/klink_egdi 并回写 profile，
    // 再跑一次 metasec 版本档案，最后重新拼一次（自研链 sign() 只拼一次 "?" + query + _rticket）。
    // v5 与 legacy 共用这一份，避免「拼一套、签一套」。
    private String buildPlaybackUrl(String url, LinkedHashMap<String, String> profile) {
        String withDev = withDeviceQuery(url + "?" + PlaybackSignerV5.encodeQuery(profile), profile);
        String devQuery = withDev.substring(withDev.indexOf('?') + 1);
        for (String kv : devQuery.split("&")) {
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            String k = kv.substring(0, eq);
            if (!profile.containsKey(k)) {
                try {
                    profile.put(k, java.net.URLDecoder.decode(kv.substring(eq + 1), "UTF-8"));
                } catch (Exception ignore) {
                }
            }
        }
        applyMetasecVersionProfile(profile);
        return withDeviceQuery(url + "?" + PlaybackSignerV5.encodeQuery(profile), profile);
    }

    // legacy 兜底：player/multi_video_model/v1 + 自研签名链（SignerChain/PlaybackSignerV5），不要求 metasec。
    //
    // 依据（46 份线上日志 / 2520 条真实取流请求逐条按响应体分类）：7 条成功全部来自这条路由，
    // 且都发生在 32 位机 —— nizdo1b2ni.txt（UNT403HS）2 条 len≈4400、tszepkvots.txt（AOSP on p331）
    // 5 条 len≈26600；而 video_model/v1(v5) 在 32 位机上 1198 空 / 53 成功（53 条集中在 4 台设备）。
    // legacy 不需要 metasec 6 对头也能出流，所以这里只走自研链。
    //
    // 失败不抛异常（交给调用方继续 v1），只打一行固定格式日志供现场 grep：
    // HG_LEGACY fallback route=multi_video_model/v1 code=%d len=%d ok=%b
    private JSONObject playbackPostLegacy(String vid, byte[] legacyBody, long deadline) throws Exception {
        if (!HG_LEGACY_FALLBACK_ENABLED) {
            AppLog.INSTANCE.d(TAG, "HG_LEGACY disabled（HG_LEGACY_FALLBACK_ENABLED=false）");
            return null;
        }
        if (budgetExhausted(deadline, HG_LEGACY_MIN_SEND_MS, "legacy send")) {
            return null;
        }
        String host = HostPool.at(HostPool.currentIndex());
        String base = host + HG_LEGACY_PATH;
        int code = -1;
        int len = 0;
        boolean ok = false;
        JSONObject out = null;
        try {
            // query 与 v5 共用一套（buildPlaybackQuery），legacy 额外补 is_64_runtime/is_64_device/is_x86_device：
            // 日志统计里携带这三项的请求成功率 6.5%，不带 0.63%。
            LinkedHashMap<String, String> profile = buildPlaybackQuery("legacy", 0);
            String signUrl = buildPlaybackUrl(base, profile);
            PlaybackSignerV5.Request req = com.houg.tv.sign.SignerChain.sign(signUrl, profile, legacyBody);
            if (req == null || req.url == null || req.url.isEmpty()) {
                AppLog.INSTANCE.d(TAG, "HG_LEGACY 自研链未产出 URL backend="
                        + com.houg.tv.sign.SignerChain.activeBackend());
            } else {
                LinkedHashMap<String, String> headers = new LinkedHashMap<>(req.headers);
                V5_LAST_RESP.remove();
                try {
                    JSONObject json = playbackV5Send(req.url, headers, legacyBody, "legacy",
                            hgSignerLabel(headers, false), "legacy", hgSigPairs(headers), deadline);
                    if (json != null && extractVideoModel(json, vid) != null) {
                        out = json;
                        ok = true;
                    }
                } catch (Exception se) {
                    AppLog.INSTANCE.d(TAG, "HG_LEGACY 发送失败 " + brief(se.getMessage(), 160));
                }
            }
        } catch (Exception e) {
            AppLog.INSTANCE.d(TAG, "HG_LEGACY 签名失败 " + brief(e.getMessage(), 160));
        }
        V5Resp probe = V5_LAST_RESP.get();
        if (probe != null) {
            code = probe.status;
            len = probe.len;
        }
        AppLog.INSTANCE.d(TAG, String.format(Locale.US,
                "HG_LEGACY fallback route=multi_video_model/v1 code=%d len=%d ok=%b", code, len, ok));
        return ok ? out : null;
    }

    // 自研链重打 v5：本轮最后一步（v5 空 → legacy → v1 → 这里）。
    // 线上 32 位包里 MetasecSigner.supported()==false、msSigned 恒 false，调用点在结构上不满足条件，
    // 所以 32 位机的总请求数只比现在多 legacy 那 1 次；metasec 可用机型反而从「每条路由各打 1 次」
    // 收敛成「整轮 1 次」。
    private JSONObject playbackPostV5SelfSign(String url, byte[] gzipPayload, long deadline)
            throws Exception {
        LinkedHashMap<String, String> profile = buildPlaybackQuery("v5", 0);
        String sendUrl = buildPlaybackUrl(url, profile);
        PlaybackSignerV5.Request alt = com.houg.tv.sign.SignerChain.sign(sendUrl, profile, gzipPayload);
        if (alt == null || alt.url == null || alt.url.isEmpty()) {
            return null;
        }
        if (budgetExhausted(deadline, SINGLE_SEND_MIN_MS, "v5Send(自研链最后重打)")) {
            return null;
        }
        LinkedHashMap<String, String> altHeaders = new LinkedHashMap<>(alt.headers);
        AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 末位自研链重打 v5（顺序 v5空→legacy→v1→自研链）backend="
                + com.houg.tv.sign.SignerChain.activeBackend());
        return playbackV5Send(alt.url, altHeaders, gzipPayload, "v5",
                hgSignerLabel(altHeaders, false), hgProfileLabel(0), hgSigPairs(altHeaders), deadline);
    }


    /**
     * 发送 {@link #playbackPostV5Once} 在 defer 模式下「挂起」的自研链重打请求（P0）。
     *
     * <p>只发 1 次：取出 ThreadLocal 后立刻清除，后续再调用直接返回 null。
     * 预算不足时抛 {@link HgBudgetSkipException}，由上层计 skipped_budget（不算空体）。
     */
    private JSONObject hgSendDeferredChain(long deadline) throws Exception {
        HgDeferredV5 d = HG_DEFERRED_V5.get();
        HG_DEFERRED_V5.remove();
        if (d == null) return null;
        long dl = Math.min(deadline, d.deadline);
        if (budgetExhausted(dl, SINGLE_SEND_MIN_MS, "v5Send(自研链延迟重打)")) {
            throw new HgBudgetSkipException("v5Send(自研链延迟重打)");
        }
        return playbackV5Send(d.url, d.headers, d.body, "v5-chain", hgSignerLabel(d.headers, false),
                "chain", hgSigPairs(d.headers), dl);
    }

    /**
     * 预算耗尽后的<b>最后 1 次</b> legacy/v1 兜底（P0，见 {@link #HG_BUDGET_LAST_RESORT}）。
     *
     * <p>为什么单独一个方法而不是复用 v1 循环：这里<b>不看</b>预算（预算已经耗尽，正是要越过它），
     * 也不参与空体重试/换域名/重试轮次；只发一次、6s 超时，拿到什么算什么。
     * 修前 {@code break outer} 之后 legacy/v1 与救援矩阵都被 budgetExhausted 整段跳过，
     * 用户连唯一可能成功的旧通道都打不到（retry-budget-audit.md）。
     */
    private JSONObject hgBudgetLastResortV1(byte[] v1Payload) throws Exception {
        long cap = System.currentTimeMillis() + HG_BUDGET_LAST_RESORT_TIMEOUT_MS;
        String host = HostPool.at(HostPool.currentIndex());
        AppLog.INSTANCE.e(TAG, "HG_BUDGET 预算耗尽，保留最后 1 次 v1 兜底 host="
                + hostOnly(host) + " timeout=" + HG_BUDGET_LAST_RESORT_TIMEOUT_MS + "ms", null);
        try {
            return playbackPost(host + "/novel/player/multi_video_model/v1/", v1Payload, cap,
                    "last-resort", HG_BUDGET_LAST_RESORT_TIMEOUT_MS);
        } catch (V1BizException be) {
            AppLog.INSTANCE.d(TAG, "HG_BUDGET 兜底 v1 业务码 " + be.bizCode);
            throw be;
        } catch (Exception e) {
            AppLog.INSTANCE.d(TAG, "HG_BUDGET 兜底 v1 失败 " + brief(e.getMessage(), 120));
            throw e;
        }
    }

    /**
     * 空体后的一次「真实 ABI」受控重试（只在诊断条件下才发）。
     *
     * <p><b>为什么必须重签</b>：{@code host_abi} 是 query 的一部分，两套签名栈都把它算进摘要——
     * 自研链的 {@code branch() / medusa() / gorgon()} 全部对 query 取 hash
     * （{@code PlaybackSignerV5.java:345 / :786 / :996}），metasec 签的是带 query 的整条 URL
     * （{@code NetClient.java} 里 msUrl 直接进 {@code MetasecIso.sign}）。所以只能
     * 「改档案 → 重签 → 再发」，复用首发头表会变成「签一套、发另一套」。
     *
     * <p><b>触发条件</b>（三条同时成立）：① 实发 query 里的 host_abi 仍是
     * {@link #HARDCODED_HOST_ABI}；② 本机 {@code Build.SUPPORTED_ABIS[0]} 与它不同；
     * ③ 剩余预算够再发一次。
     *
     * <p><b>预算归属</b>：这一次在既有 3 轮重试的 {@code deadline} <b>之内</b>（同一个
     * deadline 再叠一层 {@link #REALABI_RETRY_MAX_MS} 硬上限），因此不放大首播总耗时；
     * 超限直接放弃并记 {@code result=skip}。
     *
     * @return 重试拿到的响应；未触发 / 仍空体 / 异常一律 null（调用方继续走原兜底链）
     */
    private JSONObject retryWithRealHostAbi(String baseUrl, String msUrl, Map<String, String> msBase,
            LinkedHashMap<String, String> profile, byte[] body, boolean msSigned, long deadline) {
        String sentAbi = queryParam(msUrl, "host_abi");
        String realAbi = deviceHostAbi();
        if (!HARDCODED_HOST_ABI.equals(sentAbi)
                || realAbi.isEmpty() || realAbi.equalsIgnoreCase(sentAbi)) {
            return null;
        }
        long cap = Math.min(deadline, System.currentTimeMillis() + REALABI_RETRY_MAX_MS);
        if (budgetExhausted(cap, SINGLE_SEND_MIN_MS, "v5Send(realabi)")) {
            AppLog.INSTANCE.d(TAG, "HgEmptyBody retry=realabi result=skip reason=budget"
                    + " host_abi=" + realAbi);
            return null;
        }
        long start = System.currentTimeMillis();
        JSONObject out = null;
        String result = "skip";
        String err = "";
        try {
            String sendUrl = null;
            Map<String, String> sendHeaders = null;
            if (msSigned) {
                String url2 = replaceQueryParam(msUrl, "host_abi", realAbi);
                long signBudget = Math.max(1500L, Math.min(ISO_SIGN_MAX_MS,
                        cap - System.currentTimeMillis() - SINGLE_SEND_MIN_MS));
                com.houg.tv.sign.metasec.MetasecIso.Res iso =
                        com.houg.tv.sign.metasec.MetasecIso.sign(
                                com.houg.tv.App.INSTANCE.getInstance(), url2, msBase, body,
                                signBudget, "v5-realabi");
                if (iso != null && iso.signed()
                        && hasHeaderIgnoreCase(iso.headers, "X-Medusa")
                        && hasHeaderIgnoreCase(iso.headers, "X-Helios")
                        && hasHeaderIgnoreCase(iso.headers, "X-Gorgon")) {
                    sendUrl = url2;
                    sendHeaders = mergeHeadersKeepFirst(iso.headers, msBase);
                }
            } else {
                LinkedHashMap<String, String> p2 = new LinkedHashMap<>(profile);
                p2.put("host_abi", realAbi);
                PlaybackSignerV5.Request req =
                        com.houg.tv.sign.SignerChain.sign(baseUrl, p2, body);
                if (req != null && req.url != null && !req.url.isEmpty()) {
                    sendUrl = req.url;
                    sendHeaders = new LinkedHashMap<>(req.headers);
                }
            }
            if (sendUrl != null && sendHeaders != null
                    && !budgetExhausted(cap, SINGLE_SEND_MIN_MS, "v5Send(realabi)")) {
                out = playbackV5Send(sendUrl, sendHeaders, body);
                result = out != null ? "ok" : "empty";
            } else if (sendUrl == null) {
                result = "skip";
                err = " reason=sign";
            }
        } catch (Throwable t) {
            err = " err=" + t.getClass().getSimpleName();
        }
        AppLog.INSTANCE.d(TAG, "HgEmptyBody retry=realabi result=" + result
                + " host_abi=" + realAbi
                + " cost=" + (System.currentTimeMillis() - start) + "ms" + err);
        return out;
    }

    /**
     * 空体（HTTP 200 len=0）专用重试：默认 {@link #HG_EMPTY_RETRY_MAX} 轮 / 45s 自带预算 /
     * 主机 a-b 交替 / 指数退避 + ±30% 抖动，<b>首个非空 body 立即返回</b>。
     *
     * <p><b>为什么必须独立成一层</b>：真机日志 {@code fr4k4bgqfr.txt:97-98}
     * 记录同一集连续 24 次 {@code HTTP 200 len=0} 后第 25 次拿到 {@code len=18914} 成功。
     * 服务端是概率性放行 —— 但旧实现的空体预算只有「每域名 1 次 + 25s 总预算」，
     * 而 25s 里还要先付一次 AP 列表长等（真机实测 7.8s / 20.6s，17 份日志从未 true），
     * 所以根本撞不到第 25 次。这一层用独立预算把「多打」做实。
     *
     * <p><b>换主机为何免费</b>：X-Gorgon/Medusa 只绑 path+query+body，不绑 host
     * （见 {@code HostPool} 类注释），同一份签名可以换域名重放，等于换一条边缘链路。
     * {@link #withHost} 只替换 scheme://host 部分，path+query 原样保留。
     *
     * <p>失败收敛策略：
     * <ul>
     *   <li>空体耗尽 → 返回 null（与旧行为一致：让上层继续 v1 / legacy preload / rescueMatrix）；</li>
     *   <li>业务码或 412/429 这类风控信号 → 立刻停（再打只会更糟）；</li>
     *   <li>一次空体都没见过、只有异常 → 抛最后一次异常（保持旧的失败语义与日志路标）。</li>
     * </ul>
     *
     * @param parentDeadline 父级 App 通道 deadline，仅用于日志；本层用自带 45s 预算，
     *                       否则父预算快耗尽时空体重试会被「预算耗尽」直接短路成空转。
     */
    private JSONObject playbackPostV5RetryEmpty(String url, byte[] gzipPayload, int flavor,
                                                long parentDeadline, boolean selfSignLast) throws Exception {
        int cap = Math.max(1, Math.min(HG_EMPTY_RETRY_MAX, HG_EMPTY_RETRY_HARD_CAP));
        if (!HG_EMPTY_RETRY_ENABLED) {
            AppLog.INSTANCE.d(TAG, "HgEmptyRetry 已关闭（HG_EMPTY_RETRY_ENABLED=false），单发直连");
            return playbackPostV5Once(url, gzipPayload, flavor, parentDeadline, "v5",
                    HG_APLIST_FAST_PROBE ? HG_APLIST_PROBE_MS : METASEC_APLIST_MAX_WAIT_MS, selfSignLast);
        }
        // AP 列表探测只给第 1 轮：它一旦 false 就不会因「多等」变 true，每轮付 1.5s 会把 45s 吃空。
        long aplistProbeMs = HG_APLIST_FAST_PROBE ? HG_APLIST_PROBE_MS : METASEC_APLIST_MAX_WAIT_MS;
        long end = System.currentTimeMillis() + HG_EMPTY_RETRY_BUDGET_MS;
        String firstError = null;
        int rounds = 0;
        int emptyRounds = 0;
        AppLog.INSTANCE.d(TAG, "HgEmptyRetry start cap=" + cap + " budgetMs=" + HG_EMPTY_RETRY_BUDGET_MS
                + " parentLeftMs=" + budgetLeft(parentDeadline) + " hosts=" + HG_EMPTY_HOSTS.length);
        for (int round = 1; round <= cap; round++) {
            rounds = round;
            long now = System.currentTimeMillis();
            long left = end - now;
            if (left < HG_EMPTY_MIN_SEND_MS) {
                AppLog.INSTANCE.d(TAG, "HgEmptyGiveUp 预算用尽 round=" + round + " empty="
                        + emptyRounds + " leftMs=" + Math.max(0L, left) + " cap=" + cap);
                break;
            }
            String host = HG_EMPTY_HOSTS[(round - 1) % HG_EMPTY_HOSTS.length];
            String roundUrl = withHost(url, host);
            long started = System.currentTimeMillis();
            try {
                JSONObject json = playbackPostV5Once(roundUrl, gzipPayload, flavor, end, "v5",
                        round == 1 ? aplistProbeMs : 0L, selfSignLast);
                if (json != null) {
                    HostPool.reportSuccess(host);
                    AppLog.INSTANCE.d(TAG, "HgEmptyRetry 成功 round=" + round + " empty=" + emptyRounds
                            + " host=" + hostOnly(host) + " costMs=" + (System.currentTimeMillis() - started));
                    return json;
                }
                emptyRounds++;
                AppLog.INSTANCE.d(TAG, "HgEmptyRetry round=" + round + " capMs=" + HG_EMPTY_RETRY_BUDGET_MS
                        + " host=" + hostOnly(host) + " empty=" + emptyRounds + "/" + cap
                        + " len=0 costMs=" + (System.currentTimeMillis() - started));
            } catch (HgBudgetSkipException b) {
                // P0 计数修正：预算不足没发出去，原样上抛让上层计 skipped_budget，
                // 不能像修前那样落进下面的 Exception 分支被记成一次「空体重试失败」。
                throw b;
            } catch (Exception e) {
                long cost = System.currentTimeMillis() - started;
                String msg = e.getClass().getSimpleName() + ":" + e.getMessage();
                if (firstError == null) {
                    firstError = msg;
                }
                boolean risk = e instanceof V5BizException || msg.contains("412") || msg.contains("429");
                AppLog.INSTANCE.d(TAG, "HgEmptyRetry round=" + round + " host=" + hostOnly(host)
                        + " 失败 costMs=" + cost + " risk=" + risk + " " + brief(msg, 160));
                if (risk) {
                    AppLog.INSTANCE.d(TAG, "HgEmptyRetry 风控/业务码信号，提前收敛 round=" + round);
                    break;
                }
            }
            long nextLeft = end - System.currentTimeMillis();
            if (nextLeft < HG_EMPTY_MIN_SEND_MS) {
                AppLog.INSTANCE.d(TAG, "HgEmptyGiveUp 预算用尽 round=" + round + " empty="
                        + emptyRounds + " leftMs=" + Math.max(0L, nextLeft) + " cap=" + cap);
                break;
            }
            long delay = round == 1 ? 0L : emptyRetryBackoffMs(round);
            if (emptyRounds >= HG_EMPTY_FASTPATH_EMPTIES) {
                delay = Math.max(HG_EMPTY_BACKOFF_BASE_MS, delay / 4);
            }
            if (delay > 0L) {
                long bounded = Math.min(delay, Math.max(0L, nextLeft - HG_EMPTY_MIN_SEND_MS));
                sleepQuiet(bounded);
            }
        }
        if (emptyRounds == 0 && firstError != null) {
            throw new Exception("空体重试无空体，最后一次失败 round=" + rounds + " " + firstError);
        }
        AppLog.INSTANCE.d(TAG, "HgEmptyRetry 结束 round=" + rounds + " empty=" + emptyRounds
                + " 交给后续 v1/legacy/rescue 链路");
        return null;
    }

    /** 空体重试第 round 轮的退避：200→400→800→1600→2000 封顶，±30% 抖动。 */
    private static long emptyRetryBackoffMs(int round) {
        int exp = Math.min(Math.max(round - 2, 0), 4);
        long capped = Math.min(HG_EMPTY_BACKOFF_BASE_MS << exp, HG_EMPTY_BACKOFF_MAX_MS);
        double jitter = java.util.concurrent.ThreadLocalRandom.current()
                .nextDouble(-HG_EMPTY_JITTER_RATIO, HG_EMPTY_JITTER_RATIO);
        return Math.max(0L, Math.round(capped * (1.0d + jitter)));
    }

    /** 把 url 的 scheme://host 换成 host，path+query+body 原样保留（签名不绑 host）。 */
    private static String withHost(String url, String host) {
        if (url == null || url.isEmpty() || host == null || host.isEmpty()) {
            return url;
        }
        int schemeEnd = url.indexOf("://");
        if (schemeEnd < 0) {
            return url;
        }
        int pathStart = url.indexOf('/', schemeEnd + 3);
        return pathStart < 0 ? host : host + url.substring(pathStart);
    }

    /** 日志用的短主机名（去掉 scheme 与 path）。 */
    private static String hostOnly(String hostUrl) {
        if (hostUrl == null) {
            return "";
        }
        String h = hostUrl.replace("https://", "").replace("http://", "");
        int slash = h.indexOf('/');
        return slash > 0 ? h.substring(0, slash) : h;
    }

    /** 日志单行化：把异常信息截断，避免一条日志刷满整个 crashlog。 */
    private static String brief(String s, int max) {
        if (s == null) {
            return "";
        }
        String one = s.replace('\n', ' ').replace('\r', ' ');
        return one.length() <= max ? one : one.substring(0, max) + "…";
    }

    /**
     * 旧行为（仅 {@code AP_WAIT_NOBLOCK=false} 时走）：空 body 后最多等
     * {@link #METASEC_APLIST_MAX_WAIT_MS}（受剩余预算约束，实现约 21s）盼 AP 列表就绪，
     * 再重签重发一次。
     *
     * <p>方法体是 2026-12-29 之前 {@code playbackPostV5} 里那段原块逐行搬出来的：
     * 等待上限、预算门槛、日志字段（{@code apListReady=} / {@code waited=}）、
     * 重签预算与发送顺序一个字没改。留作 AB 对照与线上复现基线，不要在这条路径上改语义。
     */
    private JSONObject waitApListAndResignLegacy(long deadline, String msUrl,
                                                 LinkedHashMap<String, String> msBase,
                                                 byte[] body) throws Exception {
        long remain = deadline - System.currentTimeMillis()
                - (SINGLE_SEND_MIN_MS + 1_000L);
        long waitMs = Math.max(0L, Math.min(METASEC_APLIST_MAX_WAIT_MS, remain));
        if (waitMs <= 0L) {
            return null;
        }
        AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 空 body，等 AP 列表再重签 waitMs=" + waitMs);
        boolean ready = com.houg.tv.sign.metasec.MetasecIso.awaitApListReady(
                com.houg.tv.App.INSTANCE.getInstance(), waitMs);
        AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 apListReady=" + ready + " waited="
                + (waitMs - Math.max(0L, budgetLeft(deadline) - 1500L)) + "ms waitMs=" + waitMs);
        if (!ready
                || !com.houg.tv.sign.metasec.MetasecSigner.supported()
                || com.houg.tv.sign.metasec.MetasecSigner.signDisabled()) {
            return null;
        }
        com.houg.tv.sign.metasec.MetasecIso.Res isoRe =
                com.houg.tv.sign.metasec.MetasecIso.sign(
                        com.houg.tv.App.INSTANCE.getInstance(),
                        msUrl, msBase, body,
                        Math.max(1500L, Math.min(ISO_SIGN_MAX_MS,
                                deadline - System.currentTimeMillis()
                                        - SINGLE_SEND_MIN_MS - 800L)),
                        "v5-aplist");
        Map<String, String> re = isoRe == null ? null : isoRe.headers;
        if (!hasHeaderIgnoreCase(re, "X-Medusa") || !hasHeaderIgnoreCase(re, "X-Helios")) {
            return null;
        }
        LinkedHashMap<String, String> h2 = mergeHeadersKeepFirst(re, msBase);
        if (budgetExhausted(deadline, SINGLE_SEND_MIN_MS, "v5Send(AP 就绪重签)")) {
            return null;
        }
        JSONObject again = playbackV5Send(msUrl, h2, body);
        if (again != null) {
            AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 AP 就绪重签成功");
        }
        return again;
    }

    /**
     * noblock（默认路径）：只在预算宽裕时短等 {@link #AP_WAIT_NOBLOCK_MAX_MS}，等不到立刻放行。
     *
     * <p>等待上限 = {@code min(2500ms, 剩余预算 - }{@link #AP_WAIT_NOBLOCK_SAVE_MS}{@code )}：
     * 剩余预算减掉 6s 还不够就一毫秒都不等（日志 {@code mode=skip}），免得在慢机上把
     * 「还发得出一次请求」的最后余量也等掉。等不到时 AP 采集仍在 :signer 进程后台继续，
     * 后续重试轮次（换域名 / 换栈 / 自愈）里 AP 已就绪就会自然用上，不需要在这里阻塞。
     *
     * @return 就绪且重签重发拿到 body 时返回它；否则 null（调用方继续换自研链回退）
     */
    private JSONObject waitApListAndResignNoBlock(long deadline, String msUrl,
                                                  LinkedHashMap<String, String> msBase,
                                                  byte[] body) throws Exception {
        long budgetLeftMs = budgetLeft(deadline);
        long waitMs = Math.min(AP_WAIT_NOBLOCK_MAX_MS, budgetLeftMs - AP_WAIT_NOBLOCK_SAVE_MS);
        String mode = "noblock";
        long t0 = System.currentTimeMillis();
        boolean ready;
        if (waitMs <= 0L) {
            // 预算不够：不发这一枪，只读一次缓存状态（:signer 万一已经采完了）。
            mode = "skip";
            ready = com.houg.tv.sign.metasec.MetasecIso.apListReady();
        } else {
            ready = com.houg.tv.sign.metasec.MetasecIso.awaitApListReady(
                    com.houg.tv.App.INSTANCE.getInstance(), waitMs);
        }
        long waitedMs = System.currentTimeMillis() - t0;
        // 判读用的一行：mode=noblock/skip、真实等待、是否就绪、等完还剩多少预算。
        AppLog.INSTANCE.d(TAG, "HgApWait mode=" + mode
                + " waitedMs=" + waitedMs
                + " ready=" + ready
                + " budgetLeft=" + budgetLeft(deadline)
                + " apListReady=" + com.houg.tv.sign.metasec.MetasecSigner.isApListReady());
        if (!ready) {
            return null;
        }
        if (!com.houg.tv.sign.metasec.MetasecSigner.supported()
                || com.houg.tv.sign.metasec.MetasecSigner.signDisabled()) {
            return null;
        }
        com.houg.tv.sign.metasec.MetasecIso.Res isoRe =
                com.houg.tv.sign.metasec.MetasecIso.sign(
                        com.houg.tv.App.INSTANCE.getInstance(),
                        msUrl, msBase, body,
                        Math.max(1500L, Math.min(ISO_SIGN_MAX_MS,
                                deadline - System.currentTimeMillis()
                                        - SINGLE_SEND_MIN_MS - 800L)),
                        "v5-aplist-noblock");
        Map<String, String> re = isoRe == null ? null : isoRe.headers;
        if (!hasHeaderIgnoreCase(re, "X-Medusa") || !hasHeaderIgnoreCase(re, "X-Helios")) {
            return null;
        }
        LinkedHashMap<String, String> h2 = mergeHeadersKeepFirst(re, msBase);
        if (budgetExhausted(deadline, SINGLE_SEND_MIN_MS, "v5Send(AP 就绪重签/短等)")) {
            return null;
        }
        JSONObject again = playbackV5Send(msUrl, h2, body);
        if (again != null) {
            AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 AP 就绪重签成功(短等)");
        }
        return again;
    }

    /**
     * v5 播放接口的业务码异常：把「签名/风控类」与「参数/内容类」区分开，回退判定要用。
     *
     * <p>刻意继承 RuntimeException 而不是 Exception：playbackV5Send 声明的是
     * throws Exception，若用受检异常，外层 catch (V5BizException) 会被 javac 判成
     * 「该异常在 try 中不可能抛出」而直接编译失败；改成非受检异常既能让
     * catch 合法，也不需要改动任何 throws 声明。逃逸路径行为不变：
     * fetchVideoModel 的 catch (Exception) 照样捕获它，仍是 networkErrorCount++。
     */
    private static final class V5BizException extends RuntimeException {
        final int bizCode;

        V5BizException(int bizCode) {
            super("v5 播放接口业务码 " + bizCode);
            this.bizCode = bizCode;
        }
    }

    /**
     * 签名/风控类业务码白名单。判定依据只有一条：出现这个码时，请求是否已经过了签名闸门。
     *
     * <p>官方枚举 com.dragon.read.rpc.model.VideoErr：
     * 100 FastReject / 110 IllegalAccess / 111 HitVerifyCode / 112 AppReject 是 App 级拒绝
     * 与验签/风控拒绝 —— 签名不合法时服务端回的就是这一类，换签名栈才有意义；
     * 300001 I18nVideoModelRiskControlError 是风控拒绝，同理。
     *
     * <p>101000 ServiceError 不列入：它是服务端内部错误，重发只会放大。
     * <p>明确排除 100001 ParamInvalid：实测 2003 次 100001 全部带
     * debug_info=series_ids invalid / video_id invalid，说明网关已放行、业务层已执行，
     * 换签名栈只会再拿一次同样的码。
     */
    private static boolean isSignatureBizCode(int code) {
        return code == 100 || code == 110 || code == 111 || code == 112 || code == 300001;
    }

    /** header 名大小写不敏感判存在（OkHttp 的 Headers 语义）。 */
    private static boolean containsHeader(Map<String, String> headers, String name) {
        return hasHeaderIgnoreCase(headers, name);
    }

    private static boolean hasHeaderIgnoreCase(Map<String, String> headers, String name) {
        if (headers == null) return false;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)
                    && e.getValue() != null && !e.getValue().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** metasec 三件套是否齐（与 msSigned 判定同源，大小写不敏感）。 */
    private static boolean isMetasecSigned(Map<String, String> secHeaders) {
        return hasHeaderIgnoreCase(secHeaders, "X-Medusa")
                && hasHeaderIgnoreCase(secHeaders, "X-Helios")
                && hasHeaderIgnoreCase(secHeaders, "X-Gorgon");
    }

    /**
     * 「不足 6 对 / 缺 X-Medusa」判定：返回空串表示齐全，否则返回原因。
     *
     * <p>原因串只含计数与头名，绝不含签名值——日志会随用户上传，签名值不外泄。
     * 依据：`headers=20 pairs=5` 的请求在 17 份真机日志里 181/181 全是 200 空体。
     */
    private static String pairs6Deficiency(Map<String, String> secHeaders) {
        if (secHeaders == null || secHeaders.isEmpty()) return "no-headers";
        if (!hasHeaderIgnoreCase(secHeaders, "X-Medusa")) return "no-medusa";
        if (secHeaders.size() < PAIRS6_MIN_PAIRS) {
            return "pairs=" + secHeaders.size() + "/" + PAIRS6_MIN_PAIRS;
        }
        return "";
    }

    /**
     * 重取 metasec 签名头：按 {@link #PAIRS6_RESIGN_GAP_MS} 间隔最多 {@code tries} 次，
     * 总耗时（含每次签名）不超过 {@link #PAIRS6_RESIGN_WINDOW_MS}。
     *
     * <p>拿到 6 对立刻收手；一次都没拿到时返回历史最优（调用方按「仍不足」降级处理）。
     * 全程不发业务请求、不打签名值，异常/崩溃一律吞掉——重取不许把首播拖死。
     */
    private static Map<String, String> metasecResign6(String msUrl, Map<String, String> msBase,
                                                      byte[] gzipPayload, long deadline,
                                                      String stage, int tries) {
        Map<String, String> best = null;
        long windowEnd = System.currentTimeMillis() + PAIRS6_RESIGN_WINDOW_MS;
        for (int i = 1; i <= tries; i++) {
            long now = System.currentTimeMillis();
            // 先短睡（让 native 的 AP 采集/降级标记有机会刷新），再算这次能给 native 多少预算，
            // 两次加起来不许越出 3s 窗口——预算是首播的，不是签名重试的。
            long slot = Math.min(windowEnd, now + PAIRS6_RESIGN_GAP_MS) - now;
            if (slot > 0L) {
                try {
                    Thread.sleep(slot);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            long left = windowEnd - System.currentTimeMillis();
            if (left < 300L) break;
            if (budgetExhausted(deadline, SINGLE_SEND_MIN_MS, "metasec 重签(" + stage + ")")) break;
            long budget = Math.min(PAIRS6_RESIGN_SIGN_MAX_MS, left);
            if (budget < 300L) break;
            try {
                com.houg.tv.sign.metasec.MetasecIso.Res r =
                        com.houg.tv.sign.metasec.MetasecIso.sign(
                                com.houg.tv.App.INSTANCE.getInstance(),
                                msUrl, msBase, gzipPayload, budget, stage);
                Map<String, String> h = r == null ? null : r.headers;
                if (!isMetasecSigned(h)) continue;
                if (best == null || h.size() > best.size()) best = h;
                if (pairs6Deficiency(h).isEmpty()) return h;
            } catch (Throwable t) {
                // 子进程崩/超时都按「这次没拿到」处理，绝不让闸门自己变成新的崩溃面。
                AppLog.INSTANCE.d(TAG, "HgPairs resign 异常 stage=" + stage
                        + " try=" + i + " " + t.getClass().getSimpleName());
            }
        }
        return best;
    }

    /** 大小写不敏感取头值；缺省返回 null。 */
    private static String headerValueIgnoreCase(Map<String, String> headers, String name) {
        if (headers == null) return null;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) return e.getValue();
        }
        return null;
    }

    /**
     * 安全头全集：线上成功样本（{@code signer=metasec headers=21 pairs=6}）里
     * 这 6 件必然齐全。缺任一件时网关不报错、直接回 HTTP 200 + 空体，
     * 日志里唯一的线索就是 {@code headers=20 pairs=5}。见
     * {@code docs/qa/32bit/gorgon-form.md}。
     */
    private static final String[] SEC_HEADERS_V5 = {
            "X-Gorgon", "X-Khronos", "X-Argus", "X-Ladon", "X-Helios", "X-Medusa"
    };

    /** 返回缺失的安全头（逗号分隔）；齐全返回空串。 */
    private static String missingSecHeaders(Map<String, String> headers) {
        StringBuilder sb = new StringBuilder();
        for (String name : SEC_HEADERS_V5) {
            if (!hasHeaderIgnoreCase(headers, name)) {
                if (sb.length() > 0) sb.append(',');
                sb.append(name);
            }
        }
        return sb.toString();
    }

    /**
     * 打一条 X-Gorgon 形态日志。实测四种形态：{@code 8404/4081}（官方 App
     * native 帧）、{@code 0404/xxxx}（metasec 帧）、{@code 8404/4001}
     * （我方自研链 RC4 帧，官方无此形态）、超长 base64（{@code PMx…}，
     * 老 SDK 的长帧）。见 {@code docs/qa/32bit/gorgon-form.md}。
     */
    private static String gorgonShape(Map<String, String> headers) {
        return com.houg.tv.sign.PlaybackSignerV5.gorgonShapeOf(
                headerValueIgnoreCase(headers, "X-Gorgon"));
    }

    /** 合并送签头：base 优先（大小写不敏感去重），绝不覆盖签名器返回的安全头。 */
    private static LinkedHashMap<String, String> mergeHeadersKeepFirst(
            Map<String, String> first, Map<String, String> rest) {
        LinkedHashMap<String, String> out = new LinkedHashMap<>(first);
        for (Map.Entry<String, String> e : rest.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) continue;
            if (!containsHeader(out, e.getKey())) out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    /** 上一次 v5 发送的现场（空体自曝用；线程本地，并发取不同 vid 时不会串味）。 */
    private static final class V5Resp {
        String url = "";
        int status = -1;
        int len = -1;
        String reqId = "";
    }

    private static final ThreadLocal<V5Resp> V5_LAST_RESP = new ThreadLocal<V5Resp>();

    /**
     * 空体自曝的去重窗口（ms）：同一「路由 + host_abi + 签名来源」5 秒内只打一行。
     * 一轮取流最多会走 6 次 host 重试，不去重会把同一现场刷成 6 行、把真正变化的那行淹没。
     */
    private static final long HG_EMPTY_DEDUP_MS = 5_000L;
    private static volatile String HG_EMPTY_KEY = "";
    private static volatile long HG_EMPTY_AT = 0L;

    /** 响应头里的 request-id：优先 x-tt-logid，其次 request-id（都没有返回空串）。 */
    private static String respReqId(Response resp) {
        try {
            String v = resp.header("x-tt-logid");
            if (v == null || v.isEmpty()) v = resp.header("request-id");
            return v == null ? "" : v.trim();
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 空体自曝：一次把判断「签名被拒 / 身份被拒 / 版本或 ABI 被拒」所需的最小上下文打成<b>一行</b>。
     *
     * <p>刻意不打印：完整签名头（X-Medusa / X-Gorgon 等含设备指纹与 native 内部状态）、
     * query 全文（含 did / iid / cdid 等身份参数）。did 只给 SHA-256 前 8 位——
     * 跨日志能比对同一身份，又不可逆推原文。
     */
    private static void logEmptyBodyOnce(String signSrc, LinkedHashMap<String, String> profile) {
        if (!EMPTY_BODY_DIAG_ENABLED) {
            return;
        }
        V5Resp probe = V5_LAST_RESP.get();
        String sentUrl = probe == null ? "" : probe.url;
        String hostAbi = queryParam(sentUrl, "host_abi");
        String key = withoutQuery(sentUrl) + "|" + hostAbi + "|" + signSrc;
        long now = System.currentTimeMillis();
        if (key.equals(HG_EMPTY_KEY) && now - HG_EMPTY_AT < HG_EMPTY_DEDUP_MS) return;
        HG_EMPTY_KEY = key;
        HG_EMPTY_AT = now;
        String did = queryParam(sentUrl, "device_id");
        if (did.isEmpty() && profile != null) {
            String d = profile.get("device_id");
            did = d == null ? "" : d;
        }
        String iid = queryParam(sentUrl, "iid");
        if (iid.isEmpty() && profile != null) {
            String i = profile.get("iid");
            iid = i == null ? "" : i;
        }
        String line = "HgEmptyBody vc=" + com.houg.tv.BuildConfig.VERSION_CODE
                + " abi=" + com.houg.tv.BuildConfig.ABI_TARGET
                + " host_abi=" + (hostAbi.isEmpty() ? "none" : hostAbi)
                + " did=" + shortHash(did)
                + " iid=" + (iid.isEmpty() ? "n" : "y")
                + " sign=" + signSrc
                + " status=" + (probe == null ? 200 : probe.status)
                + " len=" + (probe == null ? 0 : probe.len)
                + " url=" + withoutQuery(sentUrl)
                + " reqid=" + (probe == null || probe.reqId.isEmpty() ? "none" : probe.reqId);
        AppLog.INSTANCE.d(TAG, line);
        try {
            android.util.Log.i("HgEmptyBody", line);
        } catch (Throwable ignore) {
        }
    }

    /** 兼容旧调用点（pairs6 重签重发 / ABI 重试）：归因参数按实际发出的头推断。 */
    private JSONObject playbackV5Send(String finalUrl, Map<String, String> headers, byte[] body)
            throws Exception {
        boolean ms = hasHeaderIgnoreCase(headers, "X-Medusa");
        return playbackV5Send(finalUrl, headers, body, "v5", hgSignerLabel(headers, ms),
                "passthrough", hgSigPairs(headers),
                System.currentTimeMillis() + APP_CHANNEL_BUDGET_MS);
    }

    /**
     * 打一次 v5 取流请求。返回 null 表示「HTTP 200 + 空 body」（网关静默丢弃），
     * 由调用方决定是换签名链重试还是走兜底。
     */
    private JSONObject playbackV5Send(String finalUrl, Map<String, String> headers, byte[] body,
                                      String route, String signer, String profile, int pairs,
                                      long deadline) throws Exception {
        // P0：每一条真正发出的 v5 播放请求都过 HG_PLAY_MAX_REQUESTS 硬闸（超限抛 HgReqCapError）。
        hgPlayReqTake("v5:" + route);
        HgReq hg = new HgReq(route, signer, profile, pairs, deadline, finalUrl);
        Request.Builder rb = new Request.Builder().url(finalUrl);
        for (Map.Entry<String, String> e : headers.entrySet()) {
            rb.header(e.getKey(), e.getValue());
        }
        if (!hasHeaderIgnoreCase(headers, "Cookie")) {
            String cookie = DeviceRegister.cookieHeader();
            if (!cookie.isEmpty()) rb.header("Cookie", cookie);
        }
        rb.post(RequestBody.create(JSON_TYPE, body));
        if (!HG_REQ_SUMMARY) {
            AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 POST " + finalUrl);
        }
        try {
            try (Response resp = client.newCall(rb.build()).execute()) {
                int code = resp.code();
                hg.httpCode = code;
                byte[] bytes = resp.body() == null ? new byte[0] : resp.body().bytes();
                // 我们的常规头里写了 accept-encoding: gzip，而 OkHttp 只在它自己添加该头时
                // 才做透明解压——手动设头后它把原始 gzip 字节原样交给调用方。不解压就会
                // 把「已经放行」误判成「仍然空体」（JSON 解析抛异常 → 上层报无效数据）。
                byte[] raw = bytes;
                hg.rawLen = raw.length;
                bytes = maybeGunzip(bytes);
                hg.gzLen = hgGzLen(raw, bytes);
                String text = new String(bytes, UTF8);
                if (!HG_REQ_SUMMARY) {
                    AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 -> HTTP " + code + " len=" + raw.length
                            + (raw.length != bytes.length ? "(gunzip " + bytes.length + ")" : "")
                            + " body=" + (text.length() > 400 ? text.substring(0, 400) : text));
                }
                // 空体自曝的现场探针：只在本线程保留最近一次响应的状态 / 长度 / request-id，
                // 供 playbackPostV5 在判定空 body 时一次性打出去（不额外发请求、不改签名）。
                V5Resp probe = V5_LAST_RESP.get();
                if (probe == null) {
                    probe = new V5Resp();
                    V5_LAST_RESP.set(probe);
                }
                probe.url = finalUrl;
                probe.status = code;
                probe.len = raw.length;
                probe.reqId = respReqId(resp);
                // [exp/abi-consistency] 一行判读：变体 / 实际发出的 host_abi 与 is_64_* / HTTP 码 / 解压后长度
                // （EXP_ABI_* 全关时 AbiExp.logFetch 内部直接返回，不产生日志）
                AbiExp.logFetch(finalUrl, code, bytes.length, raw.length);
                checkClockSkew(resp.header("Date"));
                if (code != 200) {
                    hg.failed = true;
                    throw new Exception("v5 播放接口 HTTP " + code);
                }
                if (text.isEmpty()) {
                    hg.empty = true;
                    if (!HG_REQ_SUMMARY) {
                        AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 空 body 头 | via=" + resp.header("via")
                                + " | logid=" + resp.header("X-Tt-Logid")
                                + " | ip=" + resp.header("x-request-ip")
                                + " | origin=" + resp.header("X-Dsa-Origin-Status"));
                    }
                    return null;
                }
                JSONObject json = new JSONObject(text);
                int bizCode = json.optInt("Code", json.optInt("code", 0));
                hg.bizCode = bizCode;
                if (bizCode != 0) {
                    // 官方取流不判 code==0（_metasec/port/ERR_STRINGS.md §5）：
                    // WorksVideoPlayerContentKt$loadVideoModel$2 同步拿到 data 后直接读
                    // data.videoModel，靠 response/data/videoModel is empty 三个异常兜底。
                    // 也就是「业务码非 0 但 data 有效」官方照常播放，而我方此前任何非 0
                    // 码都 throw，比官方更严，会把本可播放的响应白白丢掉。
                    if (!hasAnyVideoModel(json)) {
                        hg.failed = true;
                        throw new V5BizException(bizCode);
                    }
                    if (!HG_REQ_SUMMARY) {
                        AppLog.INSTANCE.d(TAG, "PLAYBACK-V5 业务码 " + bizCode + " 但 data 有效，按官方口径继续");
                    }
                }
                return json;
            }
        } catch (Exception e) {
            // 任何异常路径都在 finally 里落一条 HgReq（code/len 已填的用已填值）
            hg.failed = true;
            throw e;
        } finally {
            hgReqFinish(hg);
        }
    }

    /**
     * 响应里有没有可用的 videoModel（官方口径：只看 data 下有没有 videoModel）。
     *
     * <p>与 {@link #extractVideoModel} 的区别：这里不知道 vid，只判断「有没有东西可播」，
     * 用于「业务码非 0 时判官方是否会照播」这一个用途。
     */
    private static boolean hasAnyVideoModel(JSONObject json) {
        return hasVideoModelIn(json.optJSONObject("data"), 0);
    }

    private static boolean hasVideoModelIn(JSONObject node, int depth) {
        if (node == null || node.length() == 0 || depth > 3) return false;
        if (nonEmptyVideoList(node)) return true;
        Object vm = node.opt("video_model");
        JSONObject model = null;
        if (vm instanceof JSONObject) {
            model = (JSONObject) vm;
        } else if (vm instanceof String) {
            try {
                model = new JSONObject((String) vm);
            } catch (Exception ignore) {
                // video_model 不是合法 JSON 就当作没有
            }
        }
        if (model != null && nonEmptyVideoList(model)) return true;
        java.util.Iterator<String> keys = node.keys();
        while (keys.hasNext()) {
            Object v = node.opt(keys.next());
            if (v instanceof JSONObject && hasVideoModelIn((JSONObject) v, depth + 1)) return true;
        }
        return false;
    }

    private static boolean nonEmptyVideoList(JSONObject node) {
        org.json.JSONArray list = node.optJSONArray("video_list");
        return list != null && list.length() > 0;
    }

    /** 官方取流请求的 15 个常规头（X-SS-STUB 按实际发送体算）。 */

    /** 取流 query/UA 的宿主版本必须与注入 metasec so 内部版本严格一致（32 位 74932，64 位 74732）。 */
    private static LinkedHashMap<String, String> applyMetasecVersionProfile(LinkedHashMap<String, String> p) {
        if (DeviceProfile.UNIFY_PROFILE) {
            // 统一画像：版本类/机型类/channel 全部由 DeviceProfile 一处产出，
            // 内容接口、注册、上报都调同一个方法，避免同进程两套画像。
            DeviceProfile.get().putMap(p);
            return p;
        }
        String vc = String.valueOf(com.houg.tv.BuildConfig.METASEC_VC);
        p.put("version_code", vc);
        p.put("version_name", com.houg.tv.BuildConfig.METASEC_VN);
        p.put("manifest_version_code", vc);
        p.put("update_version_code", vc);
        p.put("pv_player", vc);
        return p;
    }

    private LinkedHashMap<String, String> msRegularHeaders(byte[] gzBody) {
        LinkedHashMap<String, String> h = new LinkedHashMap<>();
        h.put("accept", "application/json; charset=utf-8,application/x-protobuf");
        h.put("accept-encoding", "gzip");
        h.put("content-encoding", "gzip");
        h.put("content-type", "application/json; charset=utf-8");
        h.put("lc", "101");
        h.put("passport-sdk-version", "5051452");
        h.put("sdk-version", "2");
        h.put("user-agent", DeviceProfile.UNIFY_PROFILE
                ? DeviceProfile.get().userAgentSimple()
                : "com.phoenix.read/" + com.houg.tv.BuildConfig.METASEC_VC + " (Linux; U; Android "
                        + PlaybackSignerV5.ascii(android.os.Build.VERSION.RELEASE,
                                com.houg.tv.net.RealProfile.osVersion())
                        + "; zh_CN_#Hans; " + PlaybackSignerV5.ascii(android.os.Build.MODEL,
                                com.houg.tv.net.RealProfile.model())
                        + "; Build/" + PlaybackSignerV5.ascii(android.os.Build.DISPLAY,
                                com.houg.tv.net.RealProfile.buildId())
                        + ";tt-ok/3.12.13.20)");
        h.put("x-tt-store-region", "cn-hb");
        h.put("x-tt-store-region-src", "did");
        h.put("x-vc-bdturing-sdk-version", "4.0.3.cn");
        h.put("x-xs-from-web", "0");
        h.put("x-reading-request", System.currentTimeMillis() + "-1591252686");
        h.put("x-ss-req-ticket", String.valueOf(System.currentTimeMillis()));
        h.put("x-ss-stub", stubOf(gzBody));
        return h;
    }

    /**
     * 响应体可能是 gzip 压缩体（我们手写的常规头里带 accept-encoding: gzip，
     * OkHttp 手动设头后不再透明解压）。按 gzip magic（1f 8b）判断后解压。
     */
    private static byte[] maybeGunzip(byte[] b) {
        if (b == null || b.length < 3) return b;
        if (b[0] != 0x1f || b[1] != (byte) 0x8b) return b;
        try (java.util.zip.GZIPInputStream gz =
                     new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(b))) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(Math.max(1024, b.length * 4));
            byte[] tb = new byte[8192];
            int n;
            while ((n = gz.read(tb)) > 0) bo.write(tb, 0, n);
            return bo.toByteArray();
        } catch (Throwable t) {
            AppLog.INSTANCE.d(TAG, "gunzip FAIL " + t.getClass().getSimpleName() + ":" + t.getMessage()
                    + " head=" + hexHead(b, 16) + " len=" + b.length);
            return b;
        }
    }

    /** 二进制头若干字节的 hex（排查响应编码用）。 */
    private static String hexHead(byte[] b, int n) {
        if (b == null) return "null";
        int k = Math.min(n, b.length);
        StringBuilder sb = new StringBuilder(k * 3);
        for (int i = 0; i < k; i++) {
            sb.append(String.format("%02x", b[i] & 0xFF));
            if (i + 1 < k) sb.append(' ');
        }
        return sb.toString();
    }

    /** X-SS-STUB = 大写 MD5(实际发送的压缩体)。 */
    private static String stubOf(byte[] body) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("MD5").digest(body);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte x : d) {
                sb.append(String.format("%02X", x & 0xFF));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 本机主 ABI（用于 query 的 host_abi）：取 SUPPORTED_ABIS 第一项（首选 ABI），
     * 缺失时按 is_64_device 兜底 arm64-v8a / armeabi-v7a。
     */
    private static String deviceHostAbi() {
        try {
            String[] abis = android.os.Build.SUPPORTED_ABIS;
            if (abis != null && abis.length > 0 && abis[0] != null && !abis[0].isEmpty()) {
                return abis[0];
            }
            if (android.os.Build.SUPPORTED_64_BIT_ABIS != null
                    && android.os.Build.SUPPORTED_64_BIT_ABIS.length > 0) {
                return "arm64-v8a";
            }
        } catch (Throwable ignore) {
        }
        return "armeabi-v7a";
    }

    /** 从 URL 的 query 里取一个参数（解码后）；找不到返回空串。 */
    private static String queryParam(String url, String key) {
        if (url == null) return "";
        int q = url.indexOf('?');
        if (q < 0 || q + 1 >= url.length()) return "";
        for (String kv : url.substring(q + 1).split("&")) {
            int eq = kv.indexOf('=');
            if (eq <= 0 || !kv.substring(0, eq).equals(key)) continue;
            try {
                return java.net.URLDecoder.decode(kv.substring(eq + 1), "UTF-8");
            } catch (Throwable t) {
                return kv.substring(eq + 1);
            }
        }
        return "";
    }

    /**
     * 把 URL query 里某个参数的值换掉（其余参数与顺序原样保留），用于「改 host_abi 后重签」。
     *
     * <p>必须按 {@code PlaybackSignerV5.encodeValue} 的同一口径编码，否则值本身变了、
     * 签出来的东西和语义对不上。
     */
    private static String replaceQueryParam(String url, String key, String value) {
        if (url == null) return url;
        String enc = PlaybackSignerV5.encodeValue(value);
        int q = url.indexOf('?');
        if (q < 0 || q + 1 >= url.length()) {
            return url + "?" + key + "=" + enc;
        }
        String[] parts = url.substring(q + 1).split("&");
        StringBuilder sb = new StringBuilder(url.length() + 16);
        sb.append(url, 0, q + 1);
        boolean replaced = false;
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('&');
            int eq = parts[i].indexOf('=');
            if (!replaced && eq > 0 && parts[i].substring(0, eq).equals(key)) {
                sb.append(key).append('=').append(enc);
                replaced = true;
            } else {
                sb.append(parts[i]);
            }
        }
        if (!replaced) sb.append('&').append(key).append('=').append(enc);
        return sb.toString();
    }

    /** 去掉 query 的 host+path：日志里只留路由，绝不带 did / iid / cdid 等身份参数。 */
    private static String withoutQuery(String url) {
        if (url == null) return "";
        int q = url.indexOf('?');
        return q >= 0 ? url.substring(0, q) : url;
    }

    /** 身份的短哈希（SHA-256 前 8 位 hex）：跨日志能比对同一身份，又不可逆推原文。 */
    private static String shortHash(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "none";
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(raw.trim().getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 4; i++) sb.append(String.format("%02x", d[i] & 0xFF));
            return sb.toString();
        } catch (Throwable t) {
            return "err";
        }
    }

    /**
     * 自研链的降级原因（HgSignChain 用）：直接读 {@code SignerChain} 已有的失败记录，不新加反射。
     * 空白压成 '_'，保证整行仍是单行、可 grep。
     */
    private static String signFallbackReason() {
        String why = com.houg.tv.sign.SignerChain.degradedReason();
        if (why == null || why.trim().isEmpty()) return "metasec-unsupported";
        return why.trim().replaceAll("\\s+", "_");
    }

    /**
     * 补齐官方 query 里的 5 个「SDK 注入」参数。缺它们的请求被网关静默丢弃
     * （HTTP 200 + 空 body），业务层根本不执行。
     */
    private String withDeviceQuery(String url, Map<String, String> profile) {
        if (url == null || url.isEmpty()) return url;
        StringBuilder sb = new StringBuilder(url);
        char sep = url.indexOf('?') >= 0 ? '&' : '?';
        if (url.endsWith("&") || url.endsWith("?")) sep = '\u0000';

        String rom = profile == null ? null : profile.get("rom_version");
        String klink = "";
        try {
            klink = DeviceRegister.klinkEgdi();
        } catch (Throwable ignore) {
        }
        if (klink == null) klink = "";
        klink = klink.trim();

        // 白名单基线：is_64_runtime / is_64_device / is_x86_device 曾因「纯 32 位设备带
        // is_64_device=false 在网关侧判设备能力受限，线上 0 成功」被整条删掉；该理由已被
        // 成功机日志（Skyworth 7T863_W55D，三个 false 全带、13/13 出流）推翻。
        // [exp/abi-consistency] 现在由 AbiExp 在 profile 里按变体 2/3 决定是否发，这里不再塞。
        String[][] add = {
                {"rom_version", rom == null || rom.isEmpty() ? null : rom},
                {"klink_egdi", klink.isEmpty() ? null : klink},
        };
        for (String[] kv : add) {
            if (kv[1] == null || kv[1].isEmpty()) continue;
            if (url.contains(kv[0] + "=")) continue;
            if (sep != '\u0000') {
                sb.append(sep);
                sep = '&';
            }
            sb.append(kv[0]).append('=').append(android.net.Uri.encode(kv[1]));
        }
        return sb.toString();
    }


    /**
     * 播放器签名通道：PlaybackSigner（branch-0 抖动 + 完整 Argus/Ladon + helios）+ 设备注册 Cookie。
     * 返回 null 表示「200 + 空 body」（网关挡掉），由调用方原地重试。
     */
    private JSONObject playbackPost(String url, byte[] payload, long deadline, String route)
            throws Exception {
        return playbackPost(url, payload, deadline, route, 0L);
    }

    /**
     * @param callTimeoutMs &gt;0 时用独立 OkHttp client 覆盖 callTimeout（预算兜底 v1 固定 6s），
     *                      保证「最后 1 次兜底」不会被默认超时拖成十几秒。
     */
    private JSONObject playbackPost(String url, byte[] payload, long deadline, String route,
                                    long callTimeoutMs) throws Exception {
        // P0：v1 播放请求也计入 HG_PLAY_MAX_REQUESTS 硬闸；预算耗尽后的最后 1 次兜底 v1
        // 例外（bypassCap=true）——它存在的意义就是越过预算/硬闸，否则会被自己这道闸拦掉。
        hgPlayReqTake("v1:" + route, "last-resort".equals(route));
        HgReq hg = new HgReq(route, "builtin", "fake", 0, deadline, url);
        // 播放接口用合并档案：签名基线 27 字段 + 本机真实设备字段 + 注册下发的身份。
        Map<String, String> profile = com.houg.tv.net.RealProfile.playbackProfile();
        String dev = DeviceRegister.deviceId();
        String iid = DeviceRegister.installId();
        if (dev != null && !dev.trim().isEmpty()) profile.put("device_id", dev.trim());
        if (iid != null && !iid.trim().isEmpty()) profile.put("iid", iid.trim());
        // 例外项（有实测依据，保留）：播放器 query 的 host_abi 恒 arm64-v8a，见
        // playbackPostV5 里同一行的长注释——纯 32 位机器上报真 ABI 会 200 空体。
        // [exp/abi-consistency] 与 V5 路径同一开关（变体 0 仍是原来的 arm64-v8a + 无 is_64_*）。
        profile.put("host_abi", AbiExp.hostAbi());
        AbiExp.applyIs64(profile);
        playbackSigner.updateDevice(profile);

        // 签名必须每次重算：ts/_rticket/随机数都在变，缓存即作废。
        PlaybackSigner.Request req = playbackSigner.sign(url, profile, payload);
        // x-medusa 必须随播放请求一起发：HGTV 1.3.7.x 的 multi_video_model 请求实测带它，
        // 缺这条时网关只回 200 + 0 字节。
        String khronos = req.headers.get("x-khronos");
        if (khronos != null) {
            req.headers.put("x-medusa", playbackSigner.medusa(req.url, payload, Integer.parseInt(khronos)));
        }
        // 归因上下文改用实际发出的 URL/头（query 里才有真正发出的 version_code）
        hg.url = req.url;
        hg.signer = hgSignerLabel(req.headers, false);
        hg.pairs = hgSigPairs(req.headers);
        Request.Builder rb = new Request.Builder().url(req.url);
        for (Map.Entry<String, String> e : req.headers.entrySet()) {
            rb.header(e.getKey(), e.getValue());
        }
        // 只补 Cookie：该接口对 x-tt-token 长度敏感，多带反而被判死。
        String cookie = DeviceRegister.cookieHeader();
        if (!cookie.isEmpty()) {
            rb.header("Cookie", cookie);
        }
        rb.post(RequestBody.create(JSON_TYPE, payload));
        AppLog.INSTANCE.setLastGorgon(req.headers.get("x-gorgon"));
        if (!HG_REQ_SUMMARY) {
            AppLog.INSTANCE.d(TAG, "PLAYBACK POST " + req.url);
        }

        try {
            OkHttpClient useClient = callTimeoutMs > 0L
                    ? client.newBuilder()
                    .callTimeout(callTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS).build()
                    : client;
            try (Response resp = useClient.newCall(rb.build()).execute()) {
                int code = resp.code();
                hg.httpCode = code;
                byte[] bytes = resp.body() == null ? new byte[0] : resp.body().bytes();
                byte[] raw = bytes;
                hg.rawLen = raw.length;
                bytes = maybeGunzip(bytes);
                hg.gzLen = hgGzLen(raw, bytes);
                String text = new String(bytes, UTF8);
                if (!HG_REQ_SUMMARY) {
                    AppLog.INSTANCE.d(TAG, "PLAYBACK -> HTTP " + code + " len=" + bytes.length
                            + " body=" + (text.length() > 400 ? text.substring(0, 400) : text));
                }
                // [exp/abi-consistency] 同一行判读格式，兼容回退到非 V5 取流的情况
                AbiExp.logFetch(req.url, code, bytes.length, bytes.length);
                // 日志增强（C10）：服务端 Date 与本地时钟偏差过大时，签名 ts 会被判过期，
                // 表现为 200 空 body / 业务码异常——把偏差记下来，避免再把时钟问题当身份问题查。
                checkClockSkew(resp.header("Date"));
                if (code != 200) {
                    hg.failed = true;
                    throw new Exception("播放接口 HTTP " + code);
                }
                if (text.isEmpty()) {
                    // 空 body 时记录网关响应头：线上实证空响应是源站网关主动回 200+0 字节，
                    // 记下 via / logid / 边缘 IP 才能判断用户被打到哪个节点、是否所有域名都空。
                    hg.empty = true;
                    if (!HG_REQ_SUMMARY) {
                        AppLog.INSTANCE.d(TAG, "PLAYBACK 空 body 头 | via=" + resp.header("via")
                                + " | logid=" + resp.header("X-Tt-Logid")
                                + " | ip=" + resp.header("x-request-ip")
                                + " | origin=" + resp.header("X-Dsa-Origin-Status")
                                + " | timing=" + resp.header("Server-Timing"));
                    }
                    return null; // 网关挡掉：200 + 0 字节，必须当失败
                }
                JSONObject json = new JSONObject(text);
                int bizCode = json.optInt("Code", json.optInt("code", 0));
                hg.bizCode = bizCode;
                if (bizCode != 0) {
                    hg.failed = true;
                    // P0 计数修正：业务码异常用 V1BizException 单独归类，不再混进网络错误
                    // （修前它被当成 Exception 计 networkErrorCount，还会砍掉重试轮次）。
                    throw new V1BizException(bizCode);
                }
                return json;
            }
        } catch (Exception e) {
            hg.failed = true;
            throw e;
        } finally {
            hgReqFinish(hg);
        }
    }

    /* ==================== 取流归因：HgReq / HgPlaySummary / HgEnv 实现 ==================== */

    /** 一轮取流的归因上下文：一个 HTTP 请求对应一条 {@code HgReq}。 */
    private static final class HgReq {
        final String route;
        final long deadline;
        String signer;
        String profile;
        int pairs;
        String url;
        int httpCode;
        int bizCode;
        int rawLen = -1;
        String gzLen = "-";
        boolean empty;
        boolean failed;
        boolean emitted;

        HgReq(String route, String signer, String profile, int pairs, long deadline, String url) {
            this.route = route;
            this.signer = signer;
            this.profile = profile;
            this.pairs = pairs;
            this.deadline = deadline;
            this.url = url;
        }
    }

    /** 签名类头（只数个数，绝不输出内容）。 */
    private static final String[] HG_SIG_HEADERS = {
            "x-gorgon", "x-khronos", "x-helios", "x-medusa", "x-argus", "x-ladon", "x-bogus"
    };

    /**
     * 一轮取流结束：计数 + 写一条 {@code HgReq}（开关关闭时只计数不写，旧散行原样）。
     *
     * <p>由发送方法的 finally 调用，保证「成功 / 200 空 body / 非 200 / 网络异常」
     * 都只落一行，不重不漏。
     */
    private void hgReqFinish(HgReq r) {
        if (r == null || r.emitted) return;
        r.emitted = true;
        if (r.failed) {
            hgErrCount.incrementAndGet();
        } else if (r.empty) {
            hgEmptyCount.incrementAndGet();
        } else {
            hgOkCount.incrementAndGet();
        }
        if (!HG_REQ_SUMMARY) return;
        try {
            if (r.signer != null && !"none".equals(r.signer)) hgSignerUsed = r.signer;
            String vc = hgQueryParam(r.url, "version_code");
            String vn = hgQueryParam(r.url, "version_name");
            if (vc == null || vc.isEmpty()) vc = String.valueOf(com.houg.tv.BuildConfig.METASEC_VC);
            if (vn == null || vn.isEmpty()) vn = com.houg.tv.BuildConfig.METASEC_VN;
            String code;
            if (r.httpCode == 0) {
                code = "-";
            } else if (r.httpCode != 200) {
                code = String.valueOf(r.httpCode);
            } else {
                code = String.valueOf(r.bizCode);
            }
            String left = r.deadline > 0 ? String.valueOf(budgetLeft(r.deadline)) : "-";
            AppLog.INSTANCE.d(TAG, "HgReq vc=" + vc
                    + " vn=" + vn
                    + " abi=" + hgAbiShort() + "/proc" + (hgProc64() ? "64" : "32")
                    + " profile=" + hgSafe(r.profile, "?")
                    + " signer=" + hgSafe(r.signer, "none")
                    + " pairs=" + r.pairs
                    + " route=" + hgSafe(r.route, "v5")
                    + " code=" + code
                    + " len=" + (r.rawLen < 0 ? "-" : String.valueOf(r.rawLen))
                    + " gz=" + r.gzLen
                    + " host=" + hgHostMark(r.url)
                    + " budgetLeft=" + left);
        } catch (Throwable ignore) {
            // 归因日志本身绝不影响取流
        }
    }

    /** 解压后长度：无 gzip magic 时等于 raw；解压失败（原样返回）记 "-"。 */
    private static String hgGzLen(byte[] raw, byte[] decoded) {
        if (raw == null) return "-";
        boolean gzipped = raw.length > 2 && raw[0] == 0x1f && raw[1] == (byte) 0x8b;
        if (!gzipped) return String.valueOf(raw.length);
        if (decoded == null || decoded == raw) return "-";
        return String.valueOf(decoded.length);
    }

    /** 从实际发出去的 URL query 取参数：记录真正发出的 version_code/version_name。 */
    private static String hgQueryParam(String url, String key) {
        if (url == null || key == null) return null;
        try {
            int q = url.indexOf('?');
            if (q < 0) return null;
            String qs = url.substring(q + 1);
            int hash = qs.indexOf('#');
            if (hash >= 0) qs = qs.substring(0, hash);
            for (String kv : qs.split("&")) {
                int eq = kv.indexOf('=');
                if (eq <= 0) continue;
                if (!kv.substring(0, eq).equals(key)) continue;
                return java.net.URLDecoder.decode(kv.substring(eq + 1), "UTF-8");
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    /** host 短标记：按取流候选地址/域名池次序给 a/b/c…，认不出时只留首段（≤10 字符）。 */
    private static String hgHostMark(String url) {
        String host = hgHostOf(url);
        if (host.isEmpty()) return "-";
        try {
            List<String> v5 = EndpointConfig.INSTANCE.playbackUrls(v5PlayerUrl());
            for (int i = 0; i < v5.size(); i++) {
                if (host.equals(hgHostOf(v5.get(i)))) {
                    return String.valueOf((char) ('a' + Math.min(i, 25)));
                }
            }
        } catch (Throwable ignore) {
        }
        try {
            int n = HostPool.size();
            for (int i = 0; i < n; i++) {
                if (host.equals(hgHostOf(HostPool.at(i)))) {
                    return String.valueOf((char) ('a' + Math.min(i, 25)));
                }
            }
        } catch (Throwable ignore) {
        }
        int dot = host.indexOf('.');
        String head = dot > 0 ? host.substring(0, dot) : host;
        return head.length() > 10 ? head.substring(0, 10) : head;
    }

    /** 只取 host（不含 scheme/path/query），供短标记匹配用。 */
    private static String hgHostOf(String url) {
        if (url == null) return "";
        try {
            String u = url;
            int sp = u.indexOf("://");
            if (sp >= 0) u = u.substring(sp + 3);
            int end = u.length();
            for (int i = 0; i < u.length(); i++) {
                char c = u.charAt(i);
                if (c == '/' || c == '?' || c == '#') {
                    end = i;
                    break;
                }
            }
            String host = u.substring(0, end);
            int at = host.indexOf('@');
            if (at >= 0) host = host.substring(at + 1);
            int colon = host.indexOf(':');
            if (colon > 0) host = host.substring(0, colon);
            return host;
        } catch (Throwable ignore) {
            return "";
        }
    }

    /** 签名头对数（只用于归因计数）。 */
    private static int hgSigPairs(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) return 0;
        int n = 0;
        for (String k : headers.keySet()) {
            if (k == null) continue;
            String lk = k.toLowerCase(Locale.US);
            for (String s : HG_SIG_HEADERS) {
                if (s.equals(lk)) {
                    n++;
                    break;
                }
            }
        }
        return n;
    }

    /** 签名档位标签：metasec（六头齐）/builtin（自研或 dex/so 链）/none。 */
    private static String hgSignerLabel(Map<String, String> headers, boolean metasec) {
        if (metasec) return "metasec";
        return hgSigPairs(headers) > 0 ? "builtin" : "none";
    }

    /** 档案标签：v5 flavor 0 用本机真实 Build 值；flavor 1/2 与 v1 都是写死的假档案。 */
    private static String hgProfileLabel(int flavor) {
        return flavor == 0 ? "real" : "fake";
    }

    /** 进程实际 ABI（不是设备 ABI）：32 位进程就报 32 位表里的首项。 */
    private static String hgProcessAbi() {
        boolean p64 = hgProc64();
        try {
            String[] arr = p64 ? android.os.Build.SUPPORTED_64_BIT_ABIS
                    : android.os.Build.SUPPORTED_32_BIT_ABIS;
            if (arr != null) {
                for (String a : arr) {
                    if (a != null && !a.isEmpty()) return a;
                }
            }
        } catch (Throwable ignore) {
        }
        return deviceHostAbi();
    }

    /** 短 ABI：v7a/v8a/x86/x86_64（日志里省字符，便于手机端肉眼比对）。 */
    private static String hgAbiShort() {
        String abi = hgProcessAbi();
        if ("arm64-v8a".equals(abi)) return "v8a";
        if ("armeabi-v7a".equals(abi)) return "v7a";
        if ("armeabi".equals(abi)) return "v5te";
        return abi == null || abi.isEmpty() ? "-" : abi;
    }

    /** 进程是否 64 位（API 23 之前一律按 32 位处理）。 */
    private static boolean hgProc64() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 23) return android.os.Process.is64Bit();
        } catch (Throwable ignore) {
        }
        return false;
    }

    /** kv 值净化：空白换下划线，避免一行式日志被拆词。 */
    private static String hgSafe(String v, String def) {
        if (v == null) return def;
        String s = v.trim().replace(' ', '_').replace('\n', '_').replace('\r', '_');
        return s.isEmpty() ? def : s;
    }

    /** 本集取流计数清零（PlayerActivity 每集起播前调用）。 */
    public void hgSessionReset() {
        hgOkCount.set(0);
        hgEmptyCount.set(0);
        hgErrCount.set(0);
        hgSignerUsed = "-";
    }

    /**
     * 一次播放结束时的总账行：取流轮数/结果分布 + 首帧耗时 + 解码格式 + 实际清晰度 +
     * 本次生效的签名档位。开关关闭时返回 null（调用方据此不打）。
     *
     * @param firstFrameMs 起播到首帧渲染的毫秒数，-1 表示本次没出首帧
     */
    public String hgPlaySummary(long firstFrameMs, String codec, String resolution) {
        if (!HG_REQ_SUMMARY) return null;
        try {
            int ok = hgOkCount.get();
            int empty = hgEmptyCount.get();
            int err = hgErrCount.get();
            return "HgPlaySummary rounds=" + (ok + empty + err)
                    + " ok=" + ok + " empty=" + empty + " err=" + err
                    + " firstFrameMs=" + firstFrameMs
                    + " codec=" + hgSafe(codec, "-")
                    + " resolution=" + hgSafe(resolution, "-")
                    + " signerUsed=" + hgSafe(hgSignerUsed, "-");
        } catch (Throwable ignore) {
            return null;
        }
    }

    /**
     * 三处打点共用的总账行（不读不写任何计数器，所以重复调用/多处打点不会重复计数）。
     *
     * @param state        firstframe（首帧渲染成功即刻打） / end（onDestroy、用户返回、
     *                     切集前） / fail（失败退出）
     * @param reason       只有 fail 有意义（player_init/empty_list/start_fail/io_corrupt/
     *                     soft_oom/decode/quality_unsupported/no_video_track/av1_no_frame），
     *                     其余传 "-" 或 exit/switch
     * @param firstFrameMs 起播到首帧渲染的毫秒数，-1 表示本次没出首帧
     */
    public String hgPlaySummary(String state, String reason, long firstFrameMs,
                                String codec, String resolution) {
        if (!HG_REQ_SUMMARY) return null;
        try {
            int ok = hgOkCount.get();
            int empty = hgEmptyCount.get();
            int err = hgErrCount.get();
            return "HgPlaySummary state=" + hgSafe(state, "end")
                    + " reason=" + hgSafe(reason, "-")
                    + " rounds=" + (ok + empty + err)
                    + " ok=" + ok + " empty=" + empty + " err=" + err
                    + " firstFrameMs=" + firstFrameMs
                    + " codec=" + hgSafe(codec, "-")
                    + " resolution=" + hgSafe(resolution, "-")
                    + " signerUsed=" + hgSafe(hgSignerUsed, "-");
        } catch (Throwable ignore) {
            return null;
        }
    }

    /**
     * 进程启动时的环境行：vc/vn/ABI/位数/机型/内存/系统版本/安装时间。
     * 只写一行、不读签名材料；开关关闭时返回 null。
     */
    public static String hgEnvLine() {
        if (!HG_REQ_SUMMARY) return null;
        try {
            StringBuilder sb = new StringBuilder(160);
            sb.append("HgEnv vc=").append(com.houg.tv.BuildConfig.VERSION_CODE)
                    .append(" vn=").append(com.houg.tv.BuildConfig.VERSION_NAME)
                    .append(" abi=").append(hgAbiShort())
                    .append(" proc32=").append(hgProc64() ? "0" : "1")
                    .append(" model=").append(hgSafe(android.os.Build.MODEL, "-"));
            long totalMem = 0L;
            try {
                android.app.Application app = com.houg.tv.App.INSTANCE.getInstance();
                android.app.ActivityManager am = (android.app.ActivityManager)
                        app.getSystemService(android.content.Context.ACTIVITY_SERVICE);
                if (am != null) {
                    android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
                    am.getMemoryInfo(mi);
                    totalMem = mi.totalMem;
                }
            } catch (Throwable ignore) {
            }
            sb.append(" ram=").append(totalMem > 0 ? String.valueOf(totalMem / (1024L * 1024L)) : "-")
                    .append("MB")
                    .append(" android=").append(hgSafe(android.os.Build.VERSION.RELEASE, "-"))
                    .append('/').append(android.os.Build.VERSION.SDK_INT)
                    .append(" installedAt=").append(hgInstalledAt());
            return sb.toString();
        } catch (Throwable t) {
            return "HgEnv error=" + t.getClass().getSimpleName();
        }
    }

    /** 安装时间（首次安装，yyyy-MM-dd）：区分「老用户升上来的包」与「刚装就报错」。 */
    private static String hgInstalledAt() {
        try {
            android.app.Application app = com.houg.tv.App.INSTANCE.getInstance();
            android.content.pm.PackageInfo pi = app.getPackageManager()
                    .getPackageInfo(app.getPackageName(), 0);
            return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(pi.firstInstallTime));
        } catch (Throwable ignore) {
            return "-";
        }
    }

    /**
     * 日志增强（C10）：比较服务端 {@code Date} 响应头与本地时钟。
     * 偏差超过 5 分钟时记一条告警——签名 ts 依赖本地时钟，偏差过大会被判过期，
     * 现象与「身份被判废」高度相似（200 空 body），不记下来极易误判。
     */
    private void checkClockSkew(String dateHeader) {
        if (dateHeader == null || dateHeader.isEmpty()) return;
        try {
            SimpleDateFormat fmt = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US);
            Date server = fmt.parse(dateHeader);
            if (server == null) return;
            long skew = System.currentTimeMillis() - server.getTime();
            if (Math.abs(skew) > 5L * 60 * 1000) {
                AppLog.INSTANCE.e(TAG, "本机时钟与服务端偏差 " + (skew / 1000 / 60)
                        + " 分钟（本地=" + new Date() + "，服务端=" + dateHeader
                        + "）——签名可能被判过期，请校准电视时间", null);
            }
        } catch (Exception ignored) {
            // 头格式不标准就当没有，不影响主流程
        }
    }

    /**
     * 从 multi_video_model 响应里取出 video_model 对象。
     * 响应形如 {@code {"code":0,"data":{"<vid>":{"video_model":"{\"video_list\":[...]}"}}}}；
     * video_model 通常是<b>内嵌 JSON 字符串</b>，也兼容直接是对象的情况。
     *
     * <p><b>必须按 vid 精确匹配</b>：绝不能退化成「取 data 里第一个条目」——
     * 那会在本集取不到时拿到<b>别的集</b>的播放地址，导致用户点第 5 集播出第 1 集。
     * 取不到就老实返回 null，由上层报错。
     */
    /** 解析/连接失败时把主机报给主机池，后续请求优先换一家。 */
    private static void reportHostFailure(String url, Exception e) {
        if (url == null || e == null) return;
        if (!(e instanceof java.net.UnknownHostException)
                && !(e instanceof java.net.ConnectException)
                && !(e instanceof java.net.SocketTimeoutException)) return;
        try {
            String h = android.net.Uri.parse(url).getHost();
            if (h != null && !h.isEmpty()) HostPool.reportFailure(h);
        } catch (Throwable ignore) {
        }
    }

    /**
     * 拉云端收藏（书架）。
     * GET /reading/bookapi/bookshelf/video/list/v → data.video_shelf_info[{series_id, collect_time}]
     */
    public java.util.List<CloudFavorite> fetchCloudFavorites(int count) throws Exception {
        android.content.Context ctx = com.houg.tv.App.INSTANCE.getInstance();
        String cookie = SessionStore.cookie(ctx);
        if (cookie.isEmpty()) throw new Exception("未登录");
        String url = "https://api5-normal-lq.fqnovel.com/reading/bookapi/bookshelf/video/list/v"
                + "?aid=8662&app_name=novelread&device_platform=android"
                + (DeviceProfile.UNIFY_PROFILE
                        ? "&version_code=" + DeviceProfile.get().versionCode
                          + "&version_name=" + DeviceProfile.get().versionName
                          + "&channel=" + DeviceProfile.get().channel
                        : "&version_code=74332&version_name=7.4.3.32")
                + "&count=" + count + "&offset=0";
        okhttp3.Request.Builder rb = new okhttp3.Request.Builder().url(url)
                .header("User-Agent", DeviceProfile.UNIFY_PROFILE
                        ? DeviceProfile.get().userAgentCronet()
                        : PlaybackSignerV5.ua(com.houg.tv.net.RealProfile.playbackProfile()))
                .header("Cookie", cookie);
        try (okhttp3.Response resp = client.newCall(rb.build()).execute()) {
            byte[] raw = resp.body() == null ? new byte[0] : resp.body().bytes();
            if (raw.length == 0) throw new Exception("收藏空响应");
            JSONObject jo = new JSONObject(new String(raw, "UTF-8"));
            JSONObject data = jo.optJSONObject("data");
            java.util.List<CloudFavorite> out = new java.util.ArrayList<>();
            if (data == null) return out;
            JSONArray arr = data.optJSONArray("video_shelf_info");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                out.add(new CloudFavorite(o.optString("series_id"), o.optLong("collect_time")));
            }
            AppLog.INSTANCE.d(TAG, "云收藏 " + out.size() + " 条");
            return out;
        }
    }

    /** 一条云端收藏。 */
    public static final class CloudFavorite {
        public final String seriesId;
        public final long collectTime;

        public CloudFavorite(String seriesId, long collectTime) {
            this.seriesId = seriesId;
            this.collectTime = collectTime;
        }
    }

    /** 账号信息（头像/昵称/红果号），需已扫码登录。 */
    public AccountInfo fetchAccountInfo() throws Exception {
        android.content.Context ctx = com.houg.tv.App.INSTANCE.getInstance();
        String cookie = SessionStore.cookie(ctx);
        if (cookie.isEmpty()) throw new Exception("未登录");
        String url = "https://api5-normal-lq.fqnovel.com/passport/account/info/v2/"
                + "?aid=8662&app_name=novelread&device_platform=android&language=zh";
        okhttp3.Request.Builder rb = new okhttp3.Request.Builder().url(url)
                .header("User-Agent", DeviceProfile.UNIFY_PROFILE
                        ? DeviceProfile.get().userAgentCronet()
                        : PlaybackSignerV5.ua(com.houg.tv.net.RealProfile.playbackProfile()))
                .header("Cookie", cookie);
        try (okhttp3.Response resp = client.newCall(rb.build()).execute()) {
            byte[] raw = resp.body() == null ? new byte[0] : resp.body().bytes();
            if (raw.length == 0) throw new Exception("账号信息空响应");
            JSONObject jo = new JSONObject(new String(raw, "UTF-8"));
            JSONObject data = jo.optJSONObject("data");
            if (data == null) throw new Exception("账号信息格式异常");
            if (data.optInt("error_code") != 0) {
                throw new Exception("账号信息错误 " + data.optInt("error_code")
                        + " " + data.optString("description"));
            }
            String name = data.optString("screen_name");
            if (name.isEmpty()) name = data.optString("user_name");
            AccountInfo info = new AccountInfo(
                    data.optString("avatar_url"), name,
                    data.optString("user_id_str"), data.optString("unique_id"));
            AppLog.INSTANCE.d(TAG, "账号信息 昵称=" + info.name + " uid=" + info.userId);
            return info;
        }
    }

    /** 登录账号的最小画像。 */
    public static final class AccountInfo {
        public final String avatarUrl;
        public final String name;
        public final String userId;
        public final String uniqueId;

        public AccountInfo(String avatarUrl, String name, String userId, String uniqueId) {
            this.avatarUrl = avatarUrl;
            this.name = name;
            this.userId = userId;
            this.uniqueId = uniqueId;
        }
    }

    /**
     * 拉云端观看历史（需已扫码登录）。
     *
     * GET /reading/bookapi/read_history/list/v?book_type=2
     * book_type=2 是视频类型，缺了它恒返回空（小说历史那条路）。
     * 返回字段已包含剧名/封面/集号/总集数/进度，无需再查详情：
     *   book_id=series_id, book_name, thumb_url, vid, vid_index,
     *   episode_cnt, read_timestamp_ms, current_play_position, duration
     * 分页：count + offset，next_offset 给出下一页起点。
     */
    public java.util.List<CloudHistoryItem> fetchCloudHistory(int count, int offset) throws Exception {
        android.content.Context ctx = com.houg.tv.App.INSTANCE.getInstance();
        String cookie = SessionStore.cookie(ctx);
        if (cookie.isEmpty()) throw new Exception("未登录");
        String url = "https://api5-normal-lq.fqnovel.com/reading/bookapi/read_history/list/v"
                + "?aid=8662&app_name=novelread&device_platform=android"
                + (DeviceProfile.UNIFY_PROFILE
                        ? "&version_code=" + DeviceProfile.get().versionCode
                          + "&version_name=" + DeviceProfile.get().versionName
                          + "&channel=" + DeviceProfile.get().channel
                        : "&version_code=74332&version_name=7.4.3.32")
                + "&book_type=2"
                + "&count=" + count + "&offset=" + offset;
        okhttp3.Request.Builder rb = new okhttp3.Request.Builder().url(url)
                .header("User-Agent", DeviceProfile.UNIFY_PROFILE
                        ? DeviceProfile.get().userAgentCronet()
                        : PlaybackSignerV5.ua(com.houg.tv.net.RealProfile.playbackProfile()))
                .header("Cookie", cookie);
        try (okhttp3.Response resp = client.newCall(rb.build()).execute()) {
            byte[] raw = resp.body() == null ? new byte[0] : resp.body().bytes();
            if (raw.length == 0) throw new Exception("云历史空响应");
            JSONObject jo = new JSONObject(new String(raw, "UTF-8"));
            JSONObject data = jo.optJSONObject("data");
            java.util.List<CloudHistoryItem> out = new java.util.ArrayList<>();
            if (data == null) return out;
            JSONArray arr = data.optJSONArray("data_list");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                out.add(new CloudHistoryItem(
                        o.optString("book_id"),
                        o.optString("vid"),
                        o.optLong("read_timestamp_ms"),
                        o.optInt("book_type"),
                        o.optString("book_name"),
                        o.optString("thumb_url"),
                        o.optInt("vid_index"),
                        o.optInt("episode_cnt"),
                        o.optLong("current_play_position"),
                        o.optLong("duration"),
                        o.optInt("season_index"),
                        o.optInt("is_multi_season")));
            }
            AppLog.INSTANCE.d(TAG, "云历史 " + out.size() + " 条 offset=" + offset);
            return out;
        }
    }

    /** 兼容旧调用：只拉第一页。 */
    public java.util.List<CloudHistoryItem> fetchCloudHistory(int count) throws Exception {
        return fetchCloudHistory(count, 0);
    }

    /** 一条云端观看记录。 */
    public static final class CloudHistoryItem {
        public final String seriesId;
        public final String itemId;
        public final long readTimestampMs;
        public final int bookType;
        /** 以下来自 read_history/list，详情接口都不用再调。 */
        public final String title;
        public final String cover;
        public final int episodeIndex;
        public final int episodeCount;
        public final long playPositionMs;
        public final long durationMs;
        public final int seasonIndex;
        public final int multiSeason;

        public CloudHistoryItem(String seriesId, String itemId, long readTimestampMs, int bookType,
                                String title, String cover, int episodeIndex, int episodeCount,
                                long playPositionMs, long durationMs, int seasonIndex, int multiSeason) {
            this.seriesId = seriesId;
            this.itemId = itemId;
            this.readTimestampMs = readTimestampMs;
            this.bookType = bookType;
            this.title = title;
            this.cover = cover;
            this.episodeIndex = episodeIndex;
            this.episodeCount = episodeCount;
            this.playPositionMs = playPositionMs;
            this.durationMs = durationMs;
            this.seasonIndex = seasonIndex;
            this.multiSeason = multiSeason;
        }
    }

    private JSONObject extractVideoModel(JSONObject root, String vid) {
        if (root == null) return null;
        JSONObject data = root.optJSONObject("data");
        if (data == null || data.length() == 0) return null;

        Object entry = data.opt(vid);
        if (entry instanceof JSONObject) {
            JSONObject item = (JSONObject) entry;
            JSONObject model = optModelObject(item.opt("video_model"));
            if (model != null) return model;
            // data[vid] 本身就是 video_model（个别形态）
            if (item.optJSONArray("video_list") != null) return item;
            return null;
        }

        // v5 端点形态：data["1004"][vid]（mixed_video_id_map 按 bucket key 分组）
        JSONObject bucket = data.optJSONObject("1004");
        if (bucket != null) {
            Object bEntry = bucket.opt(vid);
            if (bEntry instanceof JSONObject) {
                JSONObject model = optModelObject(((JSONObject) bEntry).opt("video_model"));
                if (model != null) return model;
            }
            if (bucket.length() > 0) {
                // bucket 里键名与 vid 不一致时取第一个条目兜底
                java.util.Iterator<String> keys = bucket.keys();
                while (keys.hasNext()) {
                    Object v = bucket.opt(keys.next());
                    JSONObject model = (v instanceof JSONObject)
                            ? optModelObject(((JSONObject) v).opt("video_model")) : null;
                    if (model != null) return model;
                }
            }
        }

        // 兼容：响应没有按 vid 分组，data 直接就是 model（或 model 的包装）。
        // 这种情况无法校验归属，仅在最新接口形态下作为兜底。
        JSONObject model = optModelObject(data.opt("video_model"));
        if (model != null) return model;
        if (data.optJSONArray("video_list") != null) return data;

        AppLog.INSTANCE.e(TAG, "videoModel 响应缺少 vid=" + vid + " 条目（data keys 数=" + data.length() + "）", null);
        return null;
    }

    /** video_model 既可能是内嵌 JSON 字符串，也可能是对象；统一转成 JSONObject。 */
    private JSONObject optModelObject(Object value) {
        if (value instanceof JSONObject) return (JSONObject) value;
        if (value instanceof String) {
            String s = ((String) value).trim();
            if (!s.isEmpty()) {
                try {
                    return new JSONObject(s);
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    public VideoModel videoModel(String vid) throws Exception {
        return videoModel(vid, 0);
    }

    /**
     * 取播放信息。
     *
     * @param maxHeight 清晰度上限（像素高）；&lt;=0 表示不限制。低端设备（Android 5.x /
     *                  小内存）由调用方传入 720，把 1080p 变体过滤掉——否则硬解
     *                  1080p HEVC 本就贴着上限，倍速或 seek 时必然掉帧/卡死。
     *                  仅当存在不超过上限的变体时才过滤，保证任何设备都有可播源。
     */
    public VideoModel videoModel(String vid, int maxHeight) throws Exception {
        return videoModel(vid, maxHeight, false);
    }

    /**
     * @param allowUnsupported true = 用户显式选了清晰度档（非「自动」）：允许使用本机
     *                         能力探测判为不可用、但服务端确实下发的编码（主要是 HEVC）。
     *                         ROM 谎报会让 1080P 电视被误判成「无 HEVC」，只留 360 的
     *                         H.264；显式选档时应给用户重试的机会。
     */
    public VideoModel videoModel(String vid, int maxHeight, boolean allowUnsupported) throws Exception {
        return videoModel(vid, maxHeight, allowUnsupported, "");
    }

    /**
     * 带 series_id 的取流入口：v5 播放路由里的详情端点在 DETAIL_PARAM_FIX 下按正形发一次，
     * 需要调用方把已知 series_id 传进来（拿不到时传空串，详情类候选直接跳过）。
     */
    public VideoModel videoModel(String vid, int maxHeight, boolean allowUnsupported,
                                 String seriesId) throws Exception {
        AppLog.INSTANCE.d(TAG, "videoModel video_id=" + vid);
        // BUG-104：身份拦截判定必须是「本次取流局部」的——NetClient 是全局单例，
        // 起播与预取下一集并发时，实例字段会被另一路请求的结果覆盖。
        AtomicBoolean appBlocked = new AtomicBoolean(false);
        // App 通道：video_model/v1（需注册身份 + Cookie）。
        // 2026-11-01 曾移除网页版公开直链兜底（当时结论是「只开放前 3 集，兜底反而
        // 把网关抖动误报成版权限制」）。2026-12-05 复核后恢复，并修正两点前提：
        // ① 配额不是恒为 3——它按 UA 分档，桌面 UA 给 5 集，移动 UA 才给 3 集
        //   （所以详情页改用 WEB_UA_DESKTOP 取 vid_list）；
        // ② 兜底只在「网页 ID 体系（v1_ 前缀）」下可用，App 数字 vid 打同一地址必 404，
        //   因此它只在 App 通道彻底失败、且本集确实是 v1_ vid 时才接管，不会掩盖
        //   网关抖动（日志里同时保留 App 通道的真实异常）。
        Exception appErr;
        try {
            return appVideoModel(vid, seriesId, maxHeight, allowUnsupported, appBlocked);
        } catch (Exception first) {
            appErr = first;
        }
        // 只有 AV1 档时换「全新设备身份」重取一次。
        //
        // HGTV（Go 核心，minireel.go）的取流策略是「一个设备身份只取一次 video_model」：
        // 每次取流都注册一个全新 identity，服务端才按通用 HEVC 下发。我们长期复用同一个
        // 身份，服务端按电视端省带宽策略下发 AV1（bytevc2）——线上 ggy6xte6gg / au20esnxau
        // / 9ur2ucc59u 都显示同一部剧里已有集变 bytevc1，说明身份越新鲜越可能拿到 HEVC。
        // 这里只在「整集只有 AV1」时换一次新身份重取，普通集完全不受影响，也不会比原来
        // 「换节点重取」多打请求（原来那次重取同样要重抓 video_model）。
        if (!appBlocked.get() && AV1_ONLY_MSG.equals(appErr.getMessage())) {
            AppLog.INSTANCE.d(TAG, "该集只下发 AV1，尝试换备用身份重取一次 vid=" + vid);
            // 必须连 video_model 一起重取：缓存里的 fallback_api 指向旧身份的同一批
            // AV1 档，只重放这一跳拿到的还是 AV1。
            try {
                // 只用预注册的备用身份（免注册、免风控计数）。没有备用身份就放弃这次
                // AV1 重取——resetIdentity+registerNow 会消耗一个新身份，而 2026-12-04
                // 的事故正是「新注册身份一律空体」：为一个非必需的档位换新身份不划算
                // （IDENTITY_POOL.md 漏点 1）。放弃后继续往下走网页兜底。
                if (!DeviceRegister.switchToBackup()) {
                    AppLog.INSTANCE.d(TAG, "AV1 重取跳过：无可用备用身份，不新注册身份");
                } else {
                    invalidatePlayModel(vid);
                    AppLog.INSTANCE.d(TAG, "AV1 重取换身份 新 device_id=" + DeviceRegister.deviceId());
                    Thread.sleep(300L);
                    return appVideoModel(vid, seriesId, maxHeight, allowUnsupported, appBlocked);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Exception retryErr) {
                appErr = retryErr;
            }
        }
        AppLog.INSTANCE.e(TAG, "App 取流失败 vid=" + vid, appErr);
        // 网页公开流兜底（免签名/免身份/免 Cookie）。只在 App 通道彻底失败后才试，
        // 且只对网页 ID 体系（v1_ 前缀）生效——数字 vid 打这条链必 404，不会误接管。
        // 失败保持静默：App 通道的真实异常才是用户该看到的原因。
        try {
            VideoModel pub = webPublicStreamModel(vid);
            if (pub != null) {
                AppLog.INSTANCE.d(TAG, "兜底命中网页公开流 vid=" + vid);
                return pub;
            }
        } catch (Exception pubErr) {
            AppLog.INSTANCE.d(TAG, "网页公开流兜底失败 vid=" + vid + " err=" + pubErr.getMessage());
        }
        if (appBlocked.get()) {
            // App 通道被「200 空 body」全拦 → 本机设备身份问题（非该集版权限制），
            // 文案指引用户自救（UI 按该文案显示「重试」= 换新身份，BUG-114）。
            throw new Exception(DEVICE_IDENTITY_FAILED_MSG, appErr);
        }
        // 其余错误（网络异常 / 密钥不可用 / 只有 AV1 / 播放信息为空…）原样上抛，
        // 用户看到的与日志里的一致，不再被任何猜测性文案覆盖。
        throw appErr;
    }

    private VideoModel appVideoModel(String vid, String seriesId, int maxHeight,
                                     boolean allowUnsupported,
                                     AtomicBoolean blockedOut) throws Exception {
        boolean[] fromCache = new boolean[1];
        JSONObject model = cachedVideoModel(vid, seriesId, blockedOut, fromCache);
        if (model == null) throw new Exception("HG播放信息为空");

        // 新路由的可用资源在 fallback_api：普通 GET（播放器 UA，免签名）拿
        // video_info.data.{key_seed, video_list{...}}，再按清晰度挑一档。
        // video_model 自带的 video_list 往往是占位数据，优先走这一跳。
        try {
            VideoModel viaFallback = fallbackStreamModel(vid, model, maxHeight, allowUnsupported);
            if (viaFallback != null) return viaFallback;
        } catch (Exception e) {
            AppLog.INSTANCE.e(TAG, "fallback_api 取流失败，回退 video_model 直读", e);
            if (fromCache[0]) {
                // 缓存里的 fallback_api 带时效，过期后这一跳必然失败：作废重取一次。
                // 重取后 fromCache 为 false，不会再递归下去。
                AppLog.INSTANCE.d(TAG, "缓存的 fallback_api 已失效，重新取流 vid=" + vid);
                invalidatePlayModel(vid);
                return appVideoModel(vid, seriesId, maxHeight, allowUnsupported, blockedOut);
            }
        }

        // 收集可播变体（h264 / h265·bytevc1=HEVC），再按设备解码能力排序选择。
        // 2026-11-11：bytevc2（ByteVC2/VVC）在 Android 无解码器，已改由取流地址
        // codec_type=1 直接要 h265，见 preferHevcCodec()。
        List<Variant> variants = new ArrayList<>();
        // 服务端本集全部可播档位（编码过滤之前）：给清晰度菜单用，避免把本机
        // 探测误判成「无 HEVC」后，用户连 720/1080 的选项都看不到。
        java.util.Set<Integer> allHeights = new java.util.HashSet<>();
        Exception keyErr = null;
        // 【检验环节1】直读路径同样记录原始档位（fallback 失败回退到这里时能看到全貌）
        StringBuilder rawDesc = new StringBuilder();
        int skippedBvc2 = 0;
        for (JSONObject v : videoListVariants(model)) {
            JSONObject meta = v.optJSONObject("video_meta");
            String codec = meta == null ? "" : meta.optString("codec_type", "").toLowerCase();
            int rawQuality = definitionHeight(meta);
            int shortSide = meta == null ? rawQuality : qualityShortSide(meta, rawQuality);
            rawDesc.append(' ').append(codec.isEmpty() ? "?" : codec).append('@')
                    .append(qualityDesc(rawQuality, shortSide));
            List<String> addrs = extractMediaAddresses(v);
            if (addrs.isEmpty()) continue;

            // 解析 encrypt_info（对齐 Go：spade_a 非空 || encrypt==true || cenc-aes-ctr 即视为加密）
            JSONObject encryption = v.optJSONObject("encrypt_info");
            byte[] cencKey = null;
            boolean encrypted = isEncrypted(encryption);
            if (encrypted) {
                String spade = encryption == null ? "" : encryption.optString("spade_a", "");
                try {
                    // 与 HGTV stream() 一致：spade_a 走 MediaCrypto.deriveKey
                    cencKey = MediaCrypto.deriveKey(spade);
                } catch (Exception e) {
                    keyErr = e;
                    AppLog.INSTANCE.e(TAG, "videoModel 密钥派生失败，跳过该变体", e);
                    continue;
                }
            }

            // bytevc2 = 字节自研 ByteVC2（H.266/VVC 家族），Android 侧没有可用解码器，
            // 一律剔除；正常取流已在 fallback 那跳把 codec_type 改成 1（h265_hvc1），
            // 见 {@link #preferHevcCodec(String)}，这里只兜底服务端连 h265 都没给的集。
            if (codec.contains("bytevc2") || codec.contains("bvc2")) {
                skippedBvc2++;
                continue;
            }
            if (shortSide > 0) allHeights.add(shortSide);

            variants.add(new Variant(codec, shortSide, rawQuality, addrs, cencKey, encrypted));
        }
        // 先按设备解码能力筛/排序（不支持 HEVC 的设备只留 H.264），再套清晰度上限
        sortVariantsForDevice(variants, allowUnsupported);

        // ===== 低端设备:限制清晰度上限 =====
        // 1080p HEVC 在 Android 5.x / 小内存设备上硬解余量极小,倍速(≥1.5x)或
        // 拖动 seek 时解码吞吐跟不上 → 掉帧卡顿、音频来不及初始化而无声。
        // 降一档到 720p 给解码器留出余量,观感损失远小于卡顿。
        // 只在「确实存在不超上限的变体」时才过滤,避免某些剧只有 1080p 时反而无源可播。
        int cappedHeight = 0;
        if (maxHeight > 0) {
            List<Variant> lower = new ArrayList<>();
            for (Variant v : variants) {
                if (v.height > 0 && v.height <= maxHeight) lower.add(v);
            }
            if (!lower.isEmpty() && lower.size() < variants.size()) {
                cappedHeight = variants.get(0).height;
                variants = lower;
            }
        }

        if (variants.isEmpty()) {
            AppLog.INSTANCE.d(TAG, "【检验环节1】video_model 直读原始下发:" + rawDesc
                    + (skippedBvc2 > 0
                    ? " | bytevc2 剔除 " + skippedBvc2 + " 档（VVC，Android 无解码器）" : "")
                    + " → 全部不可播");
            if (keyErr != null) {
                throw new Exception("HG媒体密钥不可用（片源解密失败），请换一集或稍后再试");
            }
            throw new Exception(skippedBvc2 > 0
                    ? AV1_ONLY_MSG : "没有电视可播放的清晰度");
        }
        AppLog.INSTANCE.d(TAG, "【检验环节1】video_model 直读原始下发:" + rawDesc
                + (skippedBvc2 > 0
                ? " | bytevc2 剔除 " + skippedBvc2 + " 档（VVC，Android 无解码器）" : ""));

        int duration = parseDoubleInt(model.opt("video_duration"));
        if (duration <= 0) duration = parseDoubleInt(model.opt("duration"));

        Variant selected = variants.get(0);
        AppLog.INSTANCE.d(TAG, "videoModel 取得 " + variants.size() + " 个变体，选中 codec="
                + selected.codec + " height=" + selected.height + " encrypted=" + selected.encrypted
                + " urls=" + selected.urls.size() + " duration=" + duration
                + (cappedHeight > 0 ? " [低端设备限高 " + maxHeight + "p，已从 " + cappedHeight + "p 降档]" : ""));
        return new VideoModel(vid, selected.urls, duration, "https://novel.snssdk.com/",
                selected.cencKey, selected.encrypted, variants, allHeights,
                selected.codec, selected.height);
    }

    /** {@code codec_type} 取值：1 = h265_hvc1（HEVC/H.265）。 */
    private static final int CODEC_TYPE_H265 = 1;

    /**
     * {@code codec_type} 取值：0 = h264（AVC/H.264）。
     *
     * <p>服务端未承诺 0 一定回 H.264，所以请求后必须用 {@link #hasAvcVariant}
     * 校验响应确实带了非 HEVC 档位，没带上就照旧走 h265，不能盲信。
     */
    private static final int CODEC_TYPE_H264 = 0;

    /** 「已落盘否决 HEVC」时先要 H.264 的探测预算：拿不到就尽快回退 h265，别把起播拖长。 */
    private static final long CODEC_H264_PROBE_BUDGET_MS = 6000L;

    /**
     * 取流编码自适应开关（32 位/弱解码器修复，默认开启）。
     *
     * <p>开启后：设备没有 HEVC 硬解（或运行期已否决 HEVC）时，取流不再强制
     * {@code codec_type=1}（h265），改为先要 h264；只有设备真的能解 HEVC 才继续要 h265。
     * 置 false 即完全回到改动前「无条件 h265」的行为——线上出问题时的单点回滚开关，
     * 不需要改其它代码。
     */
    static final boolean CODEC_ADAPTIVE_ENABLED = true;


    /**
     * 取流/选档共用的 HEVC 放行判定，口径与 {@link #sortVariantsForDevice} 完全一致：
     * 运行期真解失败过（hevcVetoed）则不放行；用户显式选档（allowUnsupported）时
     * 允许试本机探测判为不可用的编码。
     */
    private static boolean hevcAcceptable(boolean allowUnsupported) {
        return !hevcVetoed && (allowUnsupported || deviceSupportsHevc());
    }

    /** 把取流地址里的 {@code codec_type} 改写成指定取值（没有该参数就追加）。 */
    private static String codecTypeUrl(String url, int codecType) {
        if (url == null || url.isEmpty()) return url;
        String pair = "codec_type=" + codecType;
        int at = url.indexOf("codec_type=");
        if (at >= 0) {
            int end = at + "codec_type=".length();
            while (end < url.length() && Character.isDigit(url.charAt(end))) end++;
            return url.substring(0, at) + pair + url.substring(end);
        }
        return url + (url.contains("?") ? "&" : "?") + pair;
    }

    /**
     * 服务端返回的 {@code video_list} 里是否真有可直接播放的 H.264（非 HEVC、非 bytevc2）档位。
     *
     * <p>判据与 {@link #fallbackStreamModel} 里真正建 {@link Variant} 的条件对齐：编码要明确
     * 是 AVC（{@code codec_type} 为空视为未知，不当作 AVC）、地址清洗后是 http(s)。
     * 宁可判成「没有 h264」回退 h265，也不拿一个不确定的档位去播。
     */
    private static boolean hasAvcVariant(JSONObject info) {
        JSONObject videoList = info == null ? null : info.optJSONObject("video_list");
        if (videoList == null) return false;
        for (java.util.Iterator<String> it = videoList.keys(); it.hasNext();) {
            JSONObject v = videoList.optJSONObject(it.next());
            if (v == null) continue;
            String codec = v.optString("codec_type", "").toLowerCase();
            if (codec.isEmpty() || isHevc(codec)) continue;
            if (codec.contains("bytevc2") || codec.contains("bvc2")) continue;
            String main = cleanUrl(v.optString("main_url", ""));
            if (main.startsWith("https://") || main.startsWith("http://")) return true;
        }
        return false;
    }

    /** 解析 fallback 第二跳的响应体，取 {@code video_info.data}（缺失返回 null）。 */
    private static JSONObject parseFallbackInfo(String text) throws Exception {
        JSONObject info = new JSONObject(text).optJSONObject("video_info");
        return info == null ? null : info.optJSONObject("data");
    }

    /**
     * 设备无 HEVC 硬解时的 h264 探测：把 codec_type 改成 {@link #CODEC_TYPE_H264} 要一次，
     * 响应里确实有 H.264 档位才算成功；否则（服务端不认这个取值 / 网络失败）返回 null，
     * 由调用方回退 h265——保证改动在任何情况下都不比原来更差。
     */
    private JSONObject tryAvcFallbackInfo(String fallbackUrl, boolean allowUnsupported) {
        try {
            JSONObject info = parseFallbackInfo(getPlaybackText(
                    codecTypeUrl(fallbackUrl, CODEC_TYPE_H264),
                    System.currentTimeMillis() + CODEC_H264_PROBE_BUDGET_MS));
            if (hasAvcVariant(info)) {
                AppLog.INSTANCE.d(TAG, "HgTrace codec 选择 h264 原因=设备无 HEVC 硬解"
                        + "（探测=" + hevcSupportedCache + " 否决=" + hevcVetoed
                        + " 显式选档=" + allowUnsupported + "），codec_type="
                        + CODEC_TYPE_H264 + " 返回了 H.264 档位");
                return info;
            }
            AppLog.INSTANCE.d(TAG, "HgTrace codec 待回退 h265 原因=codec_type="
                    + CODEC_TYPE_H264 + " 未返回 H.264 档位（服务端未认该取值）");
        } catch (Exception e) {
            AppLog.INSTANCE.d(TAG, "HgTrace codec 待回退 h265 原因=要 h264 失败 "
                    + e.getMessage());
        }
        return null;
    }

    /**
     * 把取流地址里的 {@code codec_type} 改写成 1（h265_hvc1）。
     *
     * <p>实测（2026-11-11）：同一条 fallback 地址只改这一个参数，服务端就会换编码——
     * {@code 1} → h265（{@code gear_des_key} 写 {@code 2:h265_hvc1}）、{@code 3} → bytevc1、
     * {@code 2/4/0/5..9} → bytevc2。服务端默认给 4，于是「只有 VVC」的集在 Android 上
     * 必然报「本机无法播放」：VVC(H.266) 在 Android 侧没有解码器，连 yt-dlp 都直接把
     * bytevc2 标为不可播。改要 h265 后这类集与其它集走同一条 CENC→HEVC 链路，
     * 我们现有的解密重封装、HEVC 选档全部适用。
     */
    private static String preferHevcCodec(String url) {
        return codecTypeUrl(url, CODEC_TYPE_H265);
    }

    /**
     * 取 fallback 第二跳并解析出 {@code video_info.data} 对象。
     *
     * @param url      已带 {@code codec_type} 的取流地址
     * @param budgetMs 本次请求预算（毫秒）：h264 探测用短预算，避免拖慢起播
     * @return {@code video_info.data}；响应里没有该结构时返回 null
     */
    private JSONObject fetchFallbackInfo(String url, long budgetMs) throws Exception {
        // 第二跳单独封顶：它不属于 App 通道预算，但也不能无限重试。
        String text = getPlaybackText(url, System.currentTimeMillis() + budgetMs);
        JSONObject info = new JSONObject(text).optJSONObject("video_info");
        if (info != null) info = info.optJSONObject("data");
        return info;
    }

    /**
     * 网页公开流兜底：{@code GET <webBase>/video/public/<v1_vid>/360p.mp4}。
     *
     * <p>这条链<b>完全免签名、免身份、免 Cookie</b>，返回标准明文 H.264+AAC MP4
     * （实测扫盒：ftyp/moov/mdat/avc1/mp4a 全命中，pssh/encv/tenc 全无 ⇒ 没有 CENC
     * 加密）。是「App 通道被服务端判死」时唯一还能让用户看到画面的路。
     *
     * <p><b>只接受 {@code v1_} 前缀的 vid</b>：网页 ID 体系（{@code v1_xxx}）与 App
     * 纯数字 vid 不通用，数字 vid 打这个地址一律 404。
     *
     * @return 可用时返回只含 360p 单档的 {@link VideoModel}；不可用返回 {@code null}
     */
    private VideoModel webPublicStreamModel(String vid) throws Exception {
        if (vid == null) return null;
        String v = vid.trim();
        if (!v.startsWith("v1_")) return null;
        String base = EndpointConfig.INSTANCE.webBase();
        String url = base + "/video/public/" + encode(v) + "/360p.mp4";
        Request req = new Request.Builder().url(url)
                .header("User-Agent", WEB_UA_DESKTOP)
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .get()
                .build();
        try (Response resp = webClient.newCall(req).execute()) {
            if (resp.code() != 200) {
                AppLog.INSTANCE.d(TAG, "公开流不可用 HTTP " + resp.code() + " vid=" + v);
                return null;
            }
            String type = resp.header("Content-Type", "");
            long len = resp.body() == null ? -1 : resp.body().contentLength();
            // 只有 video/mp4 且长度可观才算「真能播」，避免把 HTML 错误页交给播放器
            if (type != null && !type.startsWith("video/")) {
                AppLog.INSTANCE.d(TAG, "公开流返回非视频类型 " + type + " vid=" + v);
                return null;
            }
            if (len >= 0 && len < 10240) {
                AppLog.INSTANCE.d(TAG, "公开流体积异常 " + len + "B vid=" + v);
                return null;
            }
        }
        List<String> urls = new ArrayList<>();
        urls.add(url);
        List<Variant> variants = new ArrayList<>();
        // 公开流只有 360p（短剧竖屏实际 360x640）
        variants.add(new Variant("h264", 360, 640, urls, null, false));
        java.util.Set<Integer> heights = new java.util.HashSet<>();
        heights.add(360);
        AppLog.INSTANCE.d(TAG, "公开流兜底可用 vid=" + v + " url=" + url);
        return new VideoModel(v, urls, 0, base + "/", null, false,
                variants, heights, "h264", 360);
    }

    /**
     * 走 {@code fallback_api} 第二跳取流：新路由 {@code video_model/v1} 的可用资源
     * 就在这个地址（video_model 自带的 video_list 多为占位数据）。
     *
     * <p>对应 HGTV {@code stream()}：普通 GET（播放器 UA，免签名）得到
     * {@code video_info.data.{key_seed, video_list{...}}}；跳过 VVC（bytevc2/bvc2），
     * 清晰度按 {@code quality_desc → height → vheight → quality → key} 依次兜底；
     * {@code key_seed} 非空则用 {@link MediaCrypto#decryptUrl} 解出真实地址，
     * {@code spade_a} 非空则派生 16 字节 CENC 内容密钥。
     */
    private VideoModel fallbackStreamModel(String vid, JSONObject model, int maxHeight,
                                           boolean allowUnsupported) throws Exception {
        String fallbackUrl = resolveFallbackApi(model);
        // 【32 位/弱解码器修复】取流编码按设备解码能力选：无 HEVC 硬解（或已落盘否决 HEVC）时
        // 先要 h264，不再无条件 codec_type=1（h265）——否则服务端只回 HEVC 档，下游
        // sortVariantsForDevice 剔完无档可选，32 位老盒子必然黑屏/INIT_FAILED。
        // 服务端是否真换编码不可控：拿到响应必须校验确实存在非 HEVC 档位，否则照旧回退 h265。
        JSONObject info = null;
        boolean avcProbed = false;
        // 已落盘否决 HEVC（HevcVeto）时先要 H.264：修复「32 位/低内存机型冷启动后又选回
        // HEVC、再被同一个码流卡死」的关键一跳，跨进程/跨启动生效。
        if (HevcVeto.shouldAvoidHevc(null)) {
            try {
                JSONObject avcInfo = fetchFallbackInfo(
                        codecTypeUrl(fallbackUrl, CODEC_TYPE_H264), CODEC_H264_PROBE_BUDGET_MS);
                if (hasAvcVariant(avcInfo)) {
                    info = avcInfo;
                    AppLog.INSTANCE.d(TAG, "HgHevcVeto action=request codec=h264 persisted=1");
                } else {
                    AppLog.INSTANCE.d(TAG,
                            "HgHevcVeto action=request codec=h264 miss=no_avc_variant");
                }
            } catch (Exception e) {
                AppLog.INSTANCE.d(TAG, "HgHevcVeto action=request codec=h264 error="
                        + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
            avcProbed = true;
        }
        if (info == null && !avcProbed && CODEC_ADAPTIVE_ENABLED && !hevcAcceptable(allowUnsupported)) {
            info = tryAvcFallbackInfo(fallbackUrl, allowUnsupported);
            avcProbed = true;
        }
        if (info == null) {
            // 第二跳单独封顶：它不属于 App 通道预算，但也不能无限重试。
            info = parseFallbackInfo(getPlaybackText(preferHevcCodec(fallbackUrl),
                    System.currentTimeMillis() + FALLBACK_TEXT_BUDGET_MS));
            boolean hevcWanted = !CODEC_ADAPTIVE_ENABLED || hevcAcceptable(allowUnsupported);
            AppLog.INSTANCE.d(TAG, "HgTrace codec 选择 h265 原因=" + (hevcWanted
                    ? (hevcVetoed ? "运行期已否决 HEVC，但服务端只有 HEVC 可要"
                            : "设备支持 HEVC 硬解")
                    : "设备无 HEVC 硬解且服务端未给 h264，退回原行为"));
        }
        if (info == null) throw new Exception("没有播放资源");
        JSONObject videoList = info.optJSONObject("video_list");
        if (videoList == null) throw new Exception("没有可用清晰度");

        String seed = info.optString("key_seed", "").trim();
        byte[] seedBytes = null;
        if (!seed.isEmpty()) {
            try {
                seedBytes = MediaCrypto.decode64(seed);
            } catch (Exception e) {
                AppLog.INSTANCE.e(TAG, "key_seed 解码失败，按明文地址处理", e);
            }
        }

        List<Variant> variants = new ArrayList<>();
        // 服务端本集全部可播档位（编码过滤之前），供清晰度菜单展示
        java.util.Set<Integer> allHeights = new java.util.HashSet<>();
        // 【检验环节1】服务端原始下发档位清单（含将被剔除的 bytevc2），
        // 真机排查「某集播不了」先看这条：资源到底给了什么、剔完剩什么。
        StringBuilder rawDesc = new StringBuilder();
        int skippedBvc2 = 0;
        for (java.util.Iterator<String> kit = videoList.keys(); kit.hasNext();) {
            String key = kit.next();
            JSONObject v = videoList.optJSONObject(key);
            if (v == null) continue;
            String codec = v.optString("codec_type", "").toLowerCase();
            int rawQuality = playbackQuality(v, key);
            int shortSide = qualityShortSide(v, rawQuality);
            rawDesc.append(' ').append(key).append('=').append(codec).append('@')
                    .append(qualityDesc(rawQuality, shortSide));
            String main = cleanUrl(v.optString("main_url", ""));
            if (main.isEmpty()) continue;
            if (seedBytes != null) {
                try {
                    main = MediaCrypto.decryptUrl(main, seedBytes);
                } catch (Exception e) {
                    AppLog.INSTANCE.e(TAG, "decryptUrl 失败，跳过 " + key, e);
                    continue;
                }
            }
            if (!main.startsWith("https://") && !main.startsWith("http://")) continue;

            byte[] cencKey = null;
            boolean encrypted = false;
            String spade = v.optString("spade_a", "").trim();
            if (!spade.isEmpty()) {
                try {
                    cencKey = MediaCrypto.deriveKey(spade);
                    encrypted = cencKey != null;
                } catch (Exception e) {
                    AppLog.INSTANCE.e(TAG, "spade_a 密钥派生失败，跳过 " + key, e);
                    continue;
                }
            }
            // bytevc2 = ByteVC2（H.266/VVC），Android 无解码器，一律剔除
            if (codec.contains("bytevc2") || codec.contains("bvc2")) {
                skippedBvc2++;
                continue;
            }

            if (shortSide > 0) allHeights.add(shortSide);

            List<String> urls = new ArrayList<>();
            urls.add(main);
            variants.add(new Variant(codec, shortSide, rawQuality, urls, cencKey, encrypted));
        }
        AppLog.INSTANCE.d(TAG, "【检验环节1】fallback 原始下发 " + videoList.length()
                + " 档:" + rawDesc + (skippedBvc2 > 0
                ? " | bytevc2 剔除 " + skippedBvc2 + " 档（VVC，Android 无解码器）" : ""));
        // 只剩 AV1（加密）时给准确结论（服务端确实没下发别的可播档位）
        if (variants.isEmpty()) {
            throw new Exception(skippedBvc2 > 0
                    ? AV1_ONLY_MSG : "没有电视可播放的清晰度");
        }

        sortVariantsForDevice(variants, allowUnsupported);

        // 上限匹配：maxHeight<=0（不限）时取最高档；>0 时取 ≤maxHeight 的最高档；
        // 全部超限才退到最低档当「兼容资源」。
        // 2.0.13 线上事故：maxHeight=0 时 selected 一直 null，被下面的兜底按下限退到最低档，
        // 结果「上限=0P 选中 360P」——自动清晰度反而永远下最低档（TCL 日志 17:20:37）。
        Variant selected;
        if (maxHeight > 0) {
            Variant match = null;
            for (Variant v : variants) {
                if (v.height > 0 && v.height <= maxHeight) {
                    match = v;
                    break;
                }
            }
            selected = match != null ? match : variants.get(variants.size() - 1);
        } else {
            // 不限上限：variants 已按高度降序，第一档即最高
            selected = variants.get(0);
        }

        // 下载顺序：把选中档排到第一。起播/预加载都是按 variants 顺序逐个下限，
        // 旧实现只挑 selected 却把全部变体原序带回去——切到 720P 时仍从 1080P 档
        // 开始下载，用户反馈「调清晰度没用」。其余档保留在后面，失败时还能顺延。
        List<Variant> ordered = new ArrayList<>(variants.size());
        ordered.add(selected);
        for (Variant v : variants) {
            if (v != selected) ordered.add(v);
        }
        variants = ordered;

        int duration = parseDoubleInt(model.opt("video_duration"));
        if (duration <= 0) duration = parseDoubleInt(model.opt("duration"));
        AppLog.INSTANCE.d(TAG, "fallback 取得 " + variants.size() + " 档，选中 codec="
                + selected.codec + " height=" + qualityDesc(selected.rawHeight, selected.height)
                + " encrypted=" + selected.encrypted + " duration=" + duration);
        return new VideoModel(vid, selected.urls, duration, "https://novel.snssdk.com/",
                selected.cencKey, selected.encrypted, variants, allHeights,
                selected.codec, selected.height);
    }

    /**
     * {@code fallback_api} 的形态不固定：可能是对象（取其 fallback_api 字段）、
     * 数组（取第 0 个）、字符串化 JSON（再解析一层）。最终必须落到一个 https 地址。
     */
    private static String resolveFallbackApi(JSONObject model) throws Exception {
        Object raw = model.opt("fallback_api");
        String value = "";
        if (raw instanceof JSONObject) {
            value = ((JSONObject) raw).optString("fallback_api", "");
        } else if (raw instanceof JSONArray) {
            Object first = ((JSONArray) raw).opt(0);
            if (first instanceof JSONObject) {
                value = ((JSONObject) first).optString("fallback_api", "");
            } else {
                value = ((JSONArray) raw).optString(0, "");
            }
        } else if (raw != null) {
            String s = raw.toString().trim();
            if (s.startsWith("{")) {
                try {
                    value = new JSONObject(s).optString("fallback_api", "");
                } catch (Exception ignore) {
                    value = s;
                }
            } else {
                value = s;
            }
        }
        value = value.trim();
        if (!value.startsWith("https://")) {
            throw new Exception("播放地址格式异常");
        }
        return value;
    }

    /** 清晰度档位：quality_desc → height → vheight → quality → 键名，依次取首个数字。 */
    private static int playbackQuality(JSONObject v, String key) {
        int q = leadingInt(v.optString("quality_desc", ""));
        if (q > 0) return q;
        q = parseDoubleInt(v.opt("height"));
        if (q > 0) return q;
        q = parseDoubleInt(v.opt("vheight"));
        if (q > 0) return q;
        q = parseDoubleInt(v.opt("quality"));
        if (q > 0) return q;
        return leadingInt(key);
    }

    /** 串里取首个连续数字（"1080p" → 1080），没有则返回 0。 */
    private static int leadingInt(String s) {
        if (s == null || s.isEmpty()) return 0;
        Matcher m = Pattern.compile("\\d+").matcher(s);
        return m.find() ? Integer.parseInt(m.group()) : 0;
    }

    /** URL 里的转义序列归一（HG下发的 main_url 常见 \\/ 和 \u0026）。 */
    private static String cleanUrl(String s) {
        return s.replace("\\/", "/")
                .replace("\\u002F", "/")
                .replace("\\u002f", "/")
                .replace("\\u0026", "&")
                .replace("&amp;", "&")
                .trim();
    }

    /**
     * fallback_api 的普通 GET：播放器 UA、免签名。
     * 按 {@code WEB_ATTEMPTS} 次退避重试；非 200 / 空体都当失败重试。
     */
    private String getPlaybackText(String url) throws Exception {
        return getPlaybackText(url, System.currentTimeMillis() + FALLBACK_TEXT_BUDGET_MS);
    }

    /**
     * fallback_api 第二跳的带预算版本：3 次尝试 × 裸 client 28s = 84s，
     * 必须由预算封顶，否则单这一跳就能吃掉用户一分半的等待。
     */
    private String getPlaybackText(String url, long deadline) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < WEB_ATTEMPTS; attempt++) {
            if (budgetExhausted(deadline, 0L, "getPlaybackText#" + (attempt + 1))) {
                break;
            }
            if (attempt > 0) {
                try {
                    Thread.sleep(WEB_RETRY_BACKOFF_MS * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try {
                Request req = new Request.Builder().url(url)
                        .header("User-Agent", DeviceProfile.UNIFY_PROFILE
                                ? DeviceProfile.get().userAgentCronet()
                                : PlaybackSigner.VIDEO_UA)
                        .header("Accept-Language", "zh-CN,zh;q=0.9")
                        .get()
                        .build();
                try (Response resp = client.newCall(req).execute()) {
                    if (resp.code() != 200) {
                        last = new Exception("播放地址 HTTP " + resp.code());
                        continue;
                    }
                    byte[] bytes = resp.body() == null ? new byte[0] : resp.body().bytes();
                    bytes = maybeGunzip(bytes);
                    if (bytes.length == 0) {
                        last = new Exception("播放地址响应为空");
                        continue;
                    }
                    return new String(bytes, UTF8);
                }
            } catch (Exception e) {
                last = e;
            }
        }
        throw last != null ? last : new Exception("播放地址请求失败");
    }

    /* ==================== 弹幕（App 版） ==================== */

    /** 弹幕分页结果：带服务端游标，供沿 cursor 链连续翻页。 */
    public static class DanmakuPage {
        public final List<DanmakuItem> items;
        public final String nextCursor;
        public final boolean hasMore;
        public final long endOffsetMs;
        public final long totalCount;

        public DanmakuPage(List<DanmakuItem> items, String nextCursor, boolean hasMore,
                           long endOffsetMs, long totalCount) {
            this.items = items;
            this.nextCursor = nextCursor;
            this.hasMore = hasMore;
            this.endOffsetMs = endOffsetMs;
            this.totalCount = totalCount;
        }
    }

    /** 生成从指定时间点起拉弹幕的种子 cursor（cursor="" 会被服务端忽略 start_offset_time，只回第一页）。 */
    public static String danmakuSeedCursor(long fromMs) {
        if (fromMs <= 0) return "";
        return "{\"start_offset_time\":0,\"end_offset_time\":" + (fromMs - 1) + "}";
    }

    public List<DanmakuItem> danmaku(String seriesId, String videoId, long startMs, long durationMs) throws Exception {
        DanmakuPage p = danmakuPage(seriesId, videoId, startMs, durationMs, "", true);
        return p.items;
    }

    /**
     * 拉一页弹幕并返回服务端游标。
     * 服务端分页只认 body.cursor：cursor 为空时恒回第一页 [0, end_offset_time)；
     * 链式翻页必须原样回传上一页的 common_list_info.cursor，并按 has_more 继续。
     */
    public DanmakuPage danmakuPage(String seriesId, String videoId, long startMs,
                                   long durationMs, String cursorRawIn, boolean filterWindow)
            throws Exception {
        String pageCursor = cursorRawIn == null ? "" : cursorRawIn;
        AppLog.INSTANCE.d(TAG, "danmaku video=" + videoId + " window=" + startMs + " cursorLen=" + pageCursor.length());

        JSONArray guide = new JSONArray();
        guide.put(1).put(3).put(4).put(2);
        JSONObject bizParam = new JSONObject();
        bizParam.put("book_id", (seriesId == null || seriesId.isEmpty()) ? videoId : seriesId);
        bizParam.put("start_offset_time", startMs);
        bizParam.put("playlet_item_duration", durationMs);
        bizParam.put("need_danmaku_guide_type", guide);

        JSONObject body = new JSONObject();
        body.put("comment_source", 601);
        body.put("server_channel", 1000);
        body.put("group_id", videoId);
        body.put("group_type", 30);
        body.put("comment_type", 20);
        body.put("sort", 1);
        body.put("count", 90);
        body.put("cursor", pageCursor);
        body.put("aid", 8662);
        body.put("compliance_status", 0);
        body.put("business_param", bizParam);

        // 弹幕接口必须走评论专用签名（普通 X-Gorgon 会返回 110001）
        JSONObject root = appPost("/novel/commentapi/comment/list/" + videoId + "/v1/", body.toString(), true);
        JSONObject data = root.optJSONObject("data");
        if (data == null) {
            throw new Exception("HG弹幕接口未返回数据");
        }

        JSONObject cli = data.optJSONObject("common_list_info");
        String nextCursorRaw = "";
        boolean hasMore = false;
        long nextMs = -1L;
        long startBound = startMs;
        long totalCount = -1L;
        if (cli != null) {
            nextCursorRaw = cli.optString("cursor", "");
            hasMore = cli.optBoolean("has_more", false);
            if (!nextCursorRaw.isEmpty()) {
                try {
                    JSONObject cursor = new JSONObject(nextCursorRaw);
                    nextMs = parseLongStr(cursor.optString("end_offset_time"));
                    startBound = parseLongStr(cursor.optString("start_offset_time"));
                    if (cursor.has("danmaku_count")) {
                        totalCount = cursor.optLong("danmaku_count", -1L);
                    }
                } catch (Exception e) {
                    AppLog.INSTANCE.e(TAG, "danmaku cursor 解析失败: " + nextCursorRaw, e);
                }
            }
        }
        if (nextMs <= 0) {
            JSONObject extra = data.optJSONObject("extra");
            long legacy = parseLongStr(extra == null ? null : extra.optString("next_query_danmaku_list_time"));
            if (legacy > 0) nextMs = legacy;
        }
        if (nextMs <= startMs) {
            nextMs = startMs + WINDOW_MS;
        }

        List<DanmakuItem> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        JSONArray list = data.optJSONArray("data_list");
        if (list != null) {
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) continue;
                JSONObject comment = item.optJSONObject("comment");
                if (comment == null) continue;
                JSONObject common = comment.optJSONObject("common");
                JSONObject content = common == null ? null : common.optJSONObject("content");
                String text = content == null ? "" : content.optString("text", "");
                String groupId = common == null ? "" : common.optString("group_id", "");
                String status = common == null ? "" : common.optString("status", "");
                JSONObject expand = comment.optJSONObject("expand");
                long offsetMs = parseLongStr(expand == null ? null : expand.optString("offset_time"));
                String id = comment.optString("comment_id", "");

                if (!"1".equals(status)) continue;
                if (!videoId.equals(groupId)) continue;
                if (filterWindow) {
                    long lo = Math.min(startMs, startBound >= 0 ? startBound : startMs);
                    if (offsetMs < lo || offsetMs >= nextMs) continue;
                } else if (offsetMs < 0 || (durationMs > 0 && offsetMs > durationMs + 10000L)) {
                    continue;
                }
                if (text == null || text.isEmpty()) continue;
                if (id == null || id.isEmpty() || id.length() > MAX_COMMENT_ID_LEN) continue;
                if (!seen.add(id)) continue;

                text = cleanDanmakuText(expandDanmakuEmoji(text));
                if (text.isEmpty()) continue;
                items.add(new DanmakuItem(id, text, offsetMs));
            }
        }
        Collections.sort(items, new Comparator<DanmakuItem>() {
            @Override
            public int compare(DanmakuItem a, DanmakuItem b) {
                return a.timeMs < b.timeMs ? -1 : (a.timeMs > b.timeMs ? 1 : 0);
            }
        });
        AppLog.INSTANCE.d(TAG, "danmaku 页返回 " + items.size() + " 条 (服务端区间 " + startBound
                + "→" + nextMs + "，hasMore=" + hasMore + "，整集 danmaku_count=" + totalCount + ")");
        return new DanmakuPage(items, nextCursorRaw, hasMore, nextMs, totalCount);
    }

    /* ==================== 搜索（网页版 + 建议接口） ==================== */

    /**
     * 关键词搜索。
     *
     * 用户反馈：搜索只显示 10 条，多季短剧显示不全。根因是网页版搜索页
     * /search/&lt;kw&gt; 的 searchList 固定只返回第一页 10 条（totalCount 却高达上百），
     * 且没有可用的分页参数。
     *
     * 解决：四路合一
     *   0) <b>官方全库搜索</b> {@code GET /reading/bookapi/search/tab/v/}（签名请求，
     *      HG App 自己用的搜索）：返回「综合」tab 的搜索结果单元格，每个单元格的
     *      {@code video_data[0].video_detail} 与详情接口同构，含 series_id / 片名 /
     *      集数，且一次就能把同一部剧的各季全列出来。这是唯一能搜到「镜像建议接口
     *      词条缺失的季」的通道（例如「…凶万倍第三季/第四季」）。
     *   1) 网页搜索页 searchList（10 条，含完整 video_data）；
     *   2) 搜索建议接口 /incent_resource/suggestion（最多约 20 条，其中
     *      word_type=="short_play_name" 的记录带完整 video_data，可突破 10 条）；
     *   3) 多季补全——识别「第N季/第N部」系列，对缺失季数再发变体查询补齐。
     * 最后按「与关键词的匹配度 + 同系列季数」排序，保证多季剧按季序排列。
     *
     * <p><b>并行 + 总预算</b>：路由页 CDN 约 50% 的请求挂起 20~30s，
     * 建议接口与官方搜索却稳定（&lt;500ms）。串行时网页页挂起会拖死整次搜索
     * （实测最坏 ~50s）；并行后谁慢谁被放弃，最坏 {@link #SEARCH_LEGS_DEADLINE_MS} 出结果。
     *
     * <p>行为与同步调用完全一致；需要边搜边出结果请用
     * {@link #search(String, SearchSink)}。
     */
    public List<Drama> search(String keyword) throws Exception {
        return search(keyword, null);
    }

    /** 搜索的流式回调：每取得一批新结果就在<b>搜索后台线程</b>上被调用一次。 */
    public interface SearchSink {
        /**
         * @param batch 本批结果：{@code done == false} 时是<b>增量</b>（调用方自行去重追加）
         * @param done  {@code true} 表示搜索已结束，此时 {@code batch} 是<b>排序后的全量</b>
         *              （含多季补全），调用方应整体替换而不是追加
         */
        void onBatch(List<Drama> batch, boolean done);
    }

    /**
     * 关键词搜索（流式版本）。
     *
     * <p>与 {@link #search(String)} 同一条并行流水线，区别是把结果<b>分批推出</b>：
     * 官方腿每翻完一页推一批、建议腿完成时推一批，全部收尾（含多季补全 + 排序）后
     * 再推一次 {@code done=true} 的全量。
     *
     * <p>意义在于首屏不再受「总预算」压制：既然结果能边拿边显示，官方腿就可以用更长的
     * {@link #SEARCH_OFFICIAL_STREAM_BUDGET_MS} 多翻几页，慢网络下也不会因为 7s 到点而
     * 把已经拿到的翻页成果整腿丢掉。返回值仍是最终全量（与 {@code done=true} 那批相同）。
     */
    public List<Drama> search(String keyword, SearchSink sink) throws Exception {
        AppLog.INSTANCE.d(TAG, "search keyword=" + keyword
                + (sink == null ? "" : " (流式)"));
        List<Drama> merged = new ArrayList<>();
        Map<String, Integer> byId = new LinkedHashMap<>();
        Set<String> idSeen = new HashSet<>();

        // ---- 0) + 1) 官方搜索 / 建议接口并行（总预算内谁没回来就放弃谁）----
        // 网页搜索页腿已摘除（2026-11-24）：hongguoduanju.com/search/ 改成纯前端渲染壳
        // （<div id="root"> 里只有 SSR 注释占位，数据全靠反爬 SDK 之后的 JS 拉取），
        // 页面里不再有 _ROUTER_DATA，extractRouterData 必然「HG页面结构异常」。
        // 这条腿不但拿不到结果，还把每次搜索的总时长拖到它失败为止（线上日志 14:31:58
        // → 14:32:04 白等 6 秒 + 每次都刷一条 [E]）。官方腿 + 建议腿都已可用，摘掉即可。
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            long start = System.currentTimeMillis();
            long legsDeadline = start + SEARCH_LEGS_DEADLINE_MS;
            // 流式时首屏不等官方腿，可以给它更长的翻页预算；同步调用维持原 7s
            long officialDeadline = sink == null ? legsDeadline
                    : start + Math.max(SEARCH_OFFICIAL_STREAM_BUDGET_MS, SEARCH_LEGS_DEADLINE_MS);
            // 官方腿是「分页增量产出」：每拿到一条就先写进 live，
            // 万一整腿超时被 cancel，也能把已取到的部分带回来，而不是归零。
            List<Drama> officialLive = Collections.synchronizedList(new ArrayList<Drama>());
            Future<List<Drama>> officialF = pool.submit(
                    () -> fetchOfficialSearchDramas(keyword, officialDeadline, officialLive, sink));
            Future<List<Drama>> sugF = pool.submit(
                    () -> fetchSuggestDramas(keyword, SEARCH_SUGGEST_COUNT));
            List<Drama> official = awaitOfficial(officialF, officialDeadline, officialLive);
            mergeDramas(merged, byId, idSeen, official);
            List<Drama> suggested = awaitLeg(sugF, legsDeadline, "建议接口");
            mergeDramas(merged, byId, idSeen, suggested);
            emitSearch(sink, suggested, false);
        } finally {
            pool.shutdownNow();
        }

        // ---- 3) 多季补全（对识别出的系列补齐缺失季数）----
        if (!merged.isEmpty()) {
            try {
                completeSeasons(keyword, merged, byId, idSeen);
            } catch (Exception e) {
                AppLog.INSTANCE.e(TAG, "search 多季补全失败（忽略）", e);
            }
        }

        sortSearchResult(merged, keyword);
        AppLog.INSTANCE.d(TAG, "search 返回 " + merged.size() + " 条（去重后）");
        emitSearch(sink, merged, true);
        return merged;
    }

    /**
     * 向 {@code sink} 推一批结果。用 {@code sink} 自身作锁，保证三条腿并发推送时
     * 批次不交错（UI 侧只需按序接收）。
     */
    private void emitSearch(SearchSink sink, List<Drama> batch, boolean done) {
        if (sink == null || (!done && (batch == null || batch.isEmpty()))) return;
        List<Drama> snapshot = batch == null
                ? new ArrayList<Drama>() : new ArrayList<Drama>(batch);
        synchronized (sink) {
            sink.onBatch(snapshot, done);
        }
    }

    /**
     * 等待搜索的一条数据腿；超时或失败都降级为空结果（另一腿照常生效），
     * 保证单路 CDN 挂起不再拖死整次搜索。
     */
    private List<Drama> awaitLeg(Future<List<Drama>> leg, long deadlineMs, String name) {
        try {
            long wait = Math.max(1L, deadlineMs - System.currentTimeMillis());
            return leg.get(wait, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            leg.cancel(true);
            AppLog.INSTANCE.e(TAG, "search " + name + "失败/超时（忽略）", e);
            return new ArrayList<>();
        }
    }

    /**
     * 官方腿专用等待：分页是「增量产出」，与 {@link #awaitLeg} 不同——超时/失败时
     * 保住 {@code live} 里<b>已取到的部分</b>，而不是整条腿归零（QA BUG-202）。
     */
    private List<Drama> awaitOfficial(Future<List<Drama>> leg, long deadlineMs, List<Drama> live) {
        try {
            long wait = Math.max(1L, deadlineMs - System.currentTimeMillis());
            return leg.get(wait, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            leg.cancel(true);
            AppLog.INSTANCE.e(TAG, "search 官方搜索失败/超时（保留已取 " + live.size() + " 条）", e);
            synchronized (live) {
                return new ArrayList<>(live);
            }
        }
    }

    /**
     * 搜索建议接口：{@code GET /incent_resource/suggestion?app_id=8662&query=<kw>&count=N}
     * 返回 {@code suggest_list}；仅取 {@code word_type=="short_play_name"} 且带有效
     * series_id 的记录。{@code video_data} 结构与搜索页一致，直接复用 parseDrama。
     */
    private List<Drama> fetchSuggestDramas(String keyword, int count) throws Exception {
        String url = EndpointConfig.INSTANCE.webBase() + "/incent_resource/suggestion?app_id=" + SUGGEST_APP_ID
                + "&query=" + encode(keyword) + "&count=" + count;
        Request.Builder rb = new Request.Builder().url(url)
                .header("User-Agent", WEB_UA)
                .header("Referer", EndpointConfig.INSTANCE.webBase() + "/")
                .header("Accept", "application/json")
                .header("Accept-Language", "zh-CN,zh;q=0.9");
        // 建议接口是搜索主数据源（网页搜索页固定只有 10 条）。原先只发一次，
        // CDN 偶发失败/返回 200+截断 JSON 就直接掉到「只有 10 条」，
        // 这里把「传输 + 解析」整体重试两轮（与 fetchRouterData 同策略）。
        Exception lastError = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(WEB_RETRY_BACKOFF_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try (Response resp = searchClient.newCall(rb.build()).execute()) {
                if (!resp.isSuccessful()) {
                    throw new Exception("HG建议接口 HTTP " + resp.code());
                }
                byte[] bytes = resp.body() == null ? new byte[0] : resp.body().bytes();
                bytes = maybeGunzip(bytes);
                String text = new String(bytes, UTF8);
                if (text.isEmpty()) {
                    lastError = new Exception("HG建议接口无响应");
                    continue;
                }
                return parseSuggestDramas(text);
            } catch (Exception e) {
                lastError = e;
                AppLog.INSTANCE.d(TAG, "建议接口失败 第" + (attempt + 1) + "次 err=" + e.getMessage());
            }
        }
        if (lastError != null) throw lastError;
        return new ArrayList<>();
    }

    /** 解析建议接口 JSON：只取 word_type=="short_play_name" 且带有效 series_id 的记录。 */
    private List<Drama> parseSuggestDramas(String text) throws org.json.JSONException {
        List<Drama> result = new ArrayList<>();
        JSONObject root = new JSONObject(text);
        JSONArray list = root.optJSONArray("suggest_list");
        if (list == null) {
            JSONObject data = root.optJSONObject("data");
            list = data == null ? null : data.optJSONArray("suggest_list");
        }
        if (list == null) return result;

        for (int i = 0; i < list.length(); i++) {
            JSONObject item = list.optJSONObject(i);
            if (item == null) continue;
            // 只认 short_play_name：它是唯一携带完整 video_data（含 series_id/封面/集数）
            // 的类型。title / common_query 类只有数字 keyword，并不对应可播放的剧集
            // （参考真果鉴 fetchHgSearchNames 同样只取 short_play_name）。
            if (!"short_play_name".equals(optText(item, "word_type"))) continue;
            JSONObject vd = item.optJSONObject("video_data");
            if (vd == null || vd.length() == 0) continue;

            Drama d = parseDrama(vd, item);
            if (d == null || d.id == null || d.id.isEmpty()) continue;
            if (!isNumericId(d.id)) continue;
            result.add(d);
        }
        return result;
    }

    /**
     * <b>官方全库搜索</b>：{@code GET /reading/bookapi/search/tab/v/?query=<kw>&count=N
     * &offset=n}（签名请求，HG App 自己用的搜索接口）。
     *
     * <p>不传 {@code search_type}：实测 short_play / comic_series / ai_series 与不传
     * 返回<b>完全一致</b>（该参数被服务端忽略），而结果里本来就同时覆盖短剧、漫剧与
     * AI 剧（{@code category_schema} 带 3D / 玄幻 等标签），不传即可全类型命中。
     *
     * <p>返回 {@code search_tabs}（综合/短剧/短视频/…），tab 的 {@code data}
     * 是搜索结果单元格；每个单元格的 {@code video_data} 是<b>数组</b>（本集首集信息），
     * 其 {@code video_detail} 与详情接口同构（series_id / series_title / series_cover /
     * episode_cnt），直接复用 parseDrama。
     *
     * <p>与镜像建议接口的本质差别：这是全库相关度检索，能把同一部剧的各季全部列出
     * （镜像建议接口只有部分季的词条，例如「…凶万倍」只有 S1/S2，S3/S4 连词条都没有）。
     *
     * <p>分页由 tab 级 {@code has_more} + {@code next_offset} 驱动，但服务端在数据取尽后
     * 仍会把 {@code has_more} 保持为 true，故这里设两道闸：<b>本页 0 条新结果即停</b>、
     * <b>下一页剩余预算不足即停</b>（{@link #SEARCH_OFFICIAL_PAGE_MIN_MS}）。结果
     * 边翻页边写入 {@code live}，即使本腿意外超时，{@link #awaitOfficial} 也能保住
     * 已取到的部分而不是整腿归零。
     *
     * <p>{@code sink} 非空时，每翻完一页就把<b>本页新增</b>推一次，实现边翻边出。
     */
    private List<Drama> fetchOfficialSearchDramas(String keyword, long deadlineMs,
                                                  List<Drama> live, SearchSink sink) throws Exception {
        Set<String> seen = new HashSet<>();
        int offset = 0;
        for (int page = 0; page < SEARCH_OFFICIAL_MAX_PAGES; page++) {
            if (System.currentTimeMillis() + SEARCH_OFFICIAL_PAGE_MIN_MS > deadlineMs) {
                AppLog.INSTANCE.d(TAG, "官方搜索预算不足，停止翻页（已取 " + live.size() + " 条）");
                break;
            }
            String path = "/reading/bookapi/search/tab/v/?query=" + encode(keyword)
                    + "&count=" + SEARCH_OFFICIAL_COUNT + "&offset=" + offset;
            JSONObject root = appGet(path);
            JSONArray tabs = root.optJSONArray("search_tabs");
            if (tabs == null) break;

            int added = 0;
            int next = -1;
            List<Drama> pageItems = new ArrayList<>();
            for (int i = 0; i < tabs.length(); i++) {
                JSONObject tab = tabs.optJSONObject(i);
                if (tab == null) continue;
                JSONArray cells = tab.optJSONArray("data");
                if (cells != null) {
                    for (int j = 0; j < cells.length(); j++) {
                        JSONObject cell = cells.optJSONObject(j);
                        if (cell == null) continue;
                        JSONArray vdArr = cell.optJSONArray("video_data");
                        if (vdArr == null || vdArr.length() == 0) continue;
                        JSONObject vd0 = vdArr.optJSONObject(0);
                        if (vd0 == null) continue;
                        Drama d = parseTabCell(vd0, cell);
                        if (d == null || d.id == null || d.id.isEmpty()
                                || !isNumericId(d.id)) continue;
                        // 杂项单元格 video_detail 无片名，parseDrama 会把标题退化成
                        // 纯数字 id——这类不是可播短剧，直接丢弃
                        if (d.title == null || d.title.isEmpty()
                                || d.title.equals(d.id)) continue;
                        if (!seen.add(d.id)) continue;
                        live.add(d);
                        pageItems.add(d);
                        added++;
                    }
                }
                if (next < 0 && tab.optBoolean("has_more", false)) {
                    next = tab.optInt("next_offset", -1);
                }
            }
            emitSearch(sink, pageItems, false);
            if (added == 0) break;
            if (next <= offset) break;
            offset = next;
        }
        AppLog.INSTANCE.d(TAG, "官方搜索返回 " + live.size() + " 条");
        synchronized (live) {
            return new ArrayList<>(live);
        }
    }

    /**
     * 官方搜索单元格 → Drama：优先取 {@code video_data[0].video_detail}（与详情接口
     * 同构），缺失时退回单元格首元素本身（series_id / title / cover / episode_cnt）。
     */
    private Drama parseTabCell(JSONObject vd0, JSONObject cell) {
        if (vd0 == null) return null;
        JSONObject detail = vd0.optJSONObject("video_detail");
        JSONObject src = (detail != null && detail.length() > 0) ? detail : vd0;
        return parseDrama(src, cell);
    }

    /** series_id 必须是纯数字（suggest 里非剧集条目会给出 "1_f8597..." 这类伪 id）。 */
    private static boolean isNumericId(String id) {
        if (id == null || id.isEmpty() || id.length() > 24) return false;
        for (int i = 0; i < id.length(); i++) {
            if (!Character.isDigit(id.charAt(i))) return false;
        }
        return true;
    }

    /** 按 series_id 去重合并，保留字段更全的那条。 */
    private static void mergeDramas(List<Drama> target, Map<String, Integer> byId,
                                    Set<String> idSeen, List<Drama> batch) {
        for (Drama d : batch) {
            if (d == null || d.id == null || d.id.isEmpty()) continue;
            if (!idSeen.add(d.id)) {
                Integer at = byId.get(d.id);
                if (at != null && at >= 0 && at < target.size()) {
                    Drama old = target.get(at);
                    // 用字段更全的新数据补齐（封面/简介/集数）
                    Drama better = richer(old, d);
                    if (better != old) target.set(at, better);
                }
                continue;
            }
            byId.put(d.id, target.size());
            target.add(d);
        }
    }

    /** 选择字段更完整的一条（封面/简介/集数非空者优先）。 */
    private static Drama richer(Drama a, Drama b) {
        int sa = score(a), sb = score(b);
        return sb > sa ? b : a;
    }

    private static int score(Drama d) {
        if (d == null) return -1;
        int s = 0;
        if (d.cover != null && !d.cover.isEmpty()) s += 3;
        if (d.intro != null && !d.intro.isEmpty()) s += 2;
        if (d.episodeCount != null && !d.episodeCount.isEmpty()) s += 1;
        if (d.remark != null && !d.remark.isEmpty()) s += 1;
        return s;
    }

    /* ---- 多季补全 ---- */

    /**
     * 详情页「同系列其他季」联动：给定本剧标题，召回该系列全部季，按季号升序返回
     * （不含本剧）。<b>缓存优先</b>，未命中三步走（准确优先）：
     *
     * <ol>
     *   <li>建议接口按裸基础名快速捞一批（&lt;300ms），能中的季直接省掉逐季探测；</li>
     *   <li>官方全库搜索按<b>裸基础名</b>捞一次：全库相关度检索一条请求就能把同一部剧
     *   的各季全部列出（原先只靠逐季拼「第N季」全名检索，7~18 个请求）；</li>
     *   <li>仍缺的季才逐季并行补全：向下补齐已见最大季以内的缺号，向上按批探到整批
     *   0 命中为止。</li>
     * </ol>
     *
     * <p>为什么还要逐季补：官方搜索有召回上限/排序，个别季可能被挤掉；逐季全名检索
     * 是兜底。整表写入 {@link #SEASON_CACHE}（含当前季，从任意一季进入都能看到其他季），
     * 24h TTL——剧集更新极慢，24h 内季表几乎不变。IO 线程调用。
     */
    public List<Drama> findSiblingSeasons(String title, String selfId) {
        long t0 = System.currentTimeMillis();
        List<Drama> out = new ArrayList<>();
        String t = title == null ? "" : title.trim();
        if (t.isEmpty()) return out;
        String[] ps = parseSeason(t);
        int cur = Integer.parseInt(ps[1]);
        String base = cur > 0 ? ps[0] : t;              // 无季标记 → 基础名就是片名
        String unit = ps[2];
        String baseKey = normTitle(base);
        if (baseKey.isEmpty()) return out;
        String cacheKey = baseKey + "#" + unit;

        // 第 0 步：缓存命中直接返回（缓存存的是完整季表，含当前季，这里过滤掉）
        CachedSeasons cached = SEASON_CACHE.get(cacheKey);
        if (cached != null && System.currentTimeMillis() - cached.at <= SEASON_CACHE_TTL_MS) {
            for (Map.Entry<Integer, Drama> e : cached.seasons.entrySet()) {
                if (e.getKey() == cur) continue;                      // 本剧所在季
                Drama d = e.getValue();
                if (selfId != null && selfId.equals(d.id)) continue;   // 本剧自身
                out.add(d);
            }
            // 整表里除当前季外没有别的季 = 该系列确无兄弟季，直接返回空，不再重复探测
            AppLog.INSTANCE.d(TAG, "findSiblingSeasons 缓存命中 " + cacheKey + " → "
                    + out.size() + " 个兄弟季（" + (System.currentTimeMillis() - t0) + "ms）");
            return out;
        }

        // 季号 → Drama（含当前季：缓存要存完整季表，输出时才过滤）
        Map<Integer, Drama> picked = new TreeMap<>();
        // 至少一路网络请求正常返回才落缓存，防止网络故障把「空表」固化 24h
        AtomicBoolean netOk = new AtomicBoolean(false);

        // 第 1 步：建议接口白捡一次（快）
        try {
            List<Drama> sug = fetchSuggestDramas(base, SEARCH_SUGGEST_COUNT);
            netOk.set(true);
            harvestSeasons(picked, sug, baseKey, unit);
        } catch (Exception e) {
            AppLog.INSTANCE.d(TAG, "findSiblingSeasons 建议接口失败 " + e.getMessage());
        }

        // 第 2 步：官方全库搜索按裸基础名捞一次（一条请求列出全系列各季）
        try {
            List<Drama> raw = new ArrayList<>();
            fetchOfficialSearchDramas(base,
                    System.currentTimeMillis() + SEARCH_OFFICIAL_PAGE_MIN_MS * 2, raw, null);
            netOk.set(true);
            harvestSeasons(picked, raw, baseKey, unit);
        } catch (Exception e) {
            AppLog.INSTANCE.d(TAG, "findSiblingSeasons 裸名全库搜索失败 " + e.getMessage());
        }

        int maxKnown = cur;
        for (Integer s : picked.keySet()) maxKnown = Math.max(maxKnown, s);

        ExecutorService pool = Executors.newFixedThreadPool(DETAIL_SEASON_PARALLEL);
        try {
            // 第 2 步 a：向下补齐已见最大季以内的缺号（含第 1 季，通常不带后缀）
            Set<Integer> down = new LinkedHashSet<>();
            for (int s = Math.max(1, maxKnown - DETAIL_SEASON_LOOKBACK); s <= maxKnown; s++) {
                if (s != cur && !picked.containsKey(s)) down.add(s);
            }
            if (!down.isEmpty()) {
                for (Drama d : probeSeasons(pool, base, unit, baseKey, selfId, down, netOk)) {
                    putBest(picked, d);
                }
            }

            // 第 2 步 b：向上按批探，整批 0 命中即停（防个别季索引缺词导致误判到头）
            int from = Math.max(1, maxKnown + 1);
            for (int b = 0; b < DETAIL_SEASON_MAX_BATCH; b++) {
                Set<Integer> batch = new LinkedHashSet<>();
                for (int i = 0; i < DETAIL_SEASON_BATCH; i++) {
                    int s = from + i;
                    if (s > SEARCH_SEASON_MAX) break;
                    if (s != cur) batch.add(s);
                }
                if (batch.isEmpty()) break;
                List<Drama> hits = probeSeasons(pool, base, unit, baseKey, selfId, batch, netOk);
                if (hits.isEmpty()) break;
                for (Drama d : hits) putBest(picked, d);
                from += DETAIL_SEASON_BATCH;
            }
        } finally {
            pool.shutdownNow();
        }

        // 整表入缓存（含当前季）：至少一路网络成功才缓存
        if (netOk.get() && !picked.isEmpty()) rememberSeasons(cacheKey, picked);

        for (Map.Entry<Integer, Drama> e : picked.entrySet()) {
            if (e.getKey() == cur) continue;                      // 本剧所在季
            Drama d = e.getValue();
            if (selfId != null && selfId.equals(d.id)) continue;   // 本剧自身
            out.add(d);
        }
        AppLog.INSTANCE.d(TAG, "findSiblingSeasons title=" + t + " → " + out.size()
                + " 个兄弟季（" + (System.currentTimeMillis() - t0) + "ms）");
        return out;
    }

    /**
     * 一批季号的并行探测：每个季号一个任务（官方全库搜索，只翻第 1 页），
     * 返回本批所有通过校验的命中（调用方自行按 id 去重合并）。
     */
    private List<Drama> probeSeasons(ExecutorService pool, String base, String unit, String baseKey,
                                     String selfId, Collection<Integer> seasons) {
        return probeSeasons(pool, base, unit, baseKey, selfId, seasons, null);
    }

    /**
     * 同上；{@code anyDone} 非空时，任一任务<b>正常完成</b>（未命中也是有效结果）
     * 即置 true，供调用方区分「确实没有这一季」与「网络整体失败」。
     */
    private List<Drama> probeSeasons(ExecutorService pool, String base, String unit, String baseKey,
                                     String selfId, Collection<Integer> seasons,
                                     AtomicBoolean anyDone) {
        List<Future<List<Drama>>> fs = new ArrayList<>();
        for (Integer si : seasons) {
            final int s = si;
            fs.add(pool.submit(() -> probeSeason(base, s, unit, baseKey, selfId)));
        }
        List<Drama> out = new ArrayList<>();
        for (int i = 0; i < fs.size(); i++) {
            List<Drama> hit;
            try {
                hit = fs.get(i).get(DETAIL_SEASON_PROBE_TIMEOUT_S, TimeUnit.SECONDS);
            } catch (Exception e) {
                AppLog.INSTANCE.d(TAG, "probeSeasons 季探测失败 " + e.getMessage());
                continue;
            }
            if (anyDone != null) anyDone.set(true);
            if (hit == null || hit.isEmpty()) continue;
            out.addAll(hit);
        }
        return out;
    }

    /** 单个季号探测：官方全库搜索按「基础名＋第N季/部」查询；第 1 季先按裸基础名查。 */
    private List<Drama> probeSeason(String base, int season, String unit, String baseKey,
                                    String selfId) {
        List<Drama> hit = new ArrayList<>();
        if (season == 1) {
            // 第 1 季通常不带「第N季」后缀（片名就是裸的基础名）
            List<Drama> raw = new ArrayList<>();
            try {
                fetchOfficialSearchDramas(base, System.currentTimeMillis()
                        + SEARCH_OFFICIAL_PAGE_MIN_MS, raw, null);
            } catch (Exception ignored) {
            }
            collectSeason(raw, season, baseKey, unit, selfId, hit);
            if (!hit.isEmpty()) return hit;
        }
        // 中文数字与阿拉伯数字两种写法各试一次（服务端对两者召回不同）
        String[] labels = new String[]{chineseNum(season), String.valueOf(season)};
        for (String label : labels) {
            String q = base + "第" + label + unit;
            List<Drama> batch = new ArrayList<>();
            try {
                fetchOfficialSearchDramas(q, System.currentTimeMillis()
                        + SEARCH_OFFICIAL_PAGE_MIN_MS, batch, null);
            } catch (Exception ignored) {
                continue;
            }
            collectSeason(batch, season, baseKey, unit, selfId, hit);
            if (!hit.isEmpty()) return hit;
        }
        return hit;
    }

    /** 从一批搜索结果里挑出「正好是目标季号」的剧（防串剧：基础名/季号/单位全对上才算）。 */
    private void collectSeason(List<Drama> batch, int season, String baseKey, String unit,
                               String selfId, List<Drama> hit) {
        for (Drama d : batch) {
            if (d == null || d.id == null || d.id.isEmpty()) continue;
            if (selfId != null && selfId.equals(d.id)) continue;
            String[] q = parseSeason(d.title);
            int s = Integer.parseInt(q[1]);
            if (s == 0) {
                // 裸片名只可能是第 1 季，且必须与基础名完全一致
                if (season == 1 && normTitle(d.title).equals(baseKey)) hit.add(d);
                continue;
            }
            if (s != season) continue;
            if (!normTitle(q[0]).equals(baseKey)) continue;
            if (!unit.isEmpty() && !unit.equals(q[2])) continue;
            hit.add(d);
        }
    }

    /**
     * 把一批候选季并入 picked：同基础名（+ 同单位），同季号留字段更全者。
     * <b>不排除当前季</b>——缓存存的是完整季表，从任意一季进入都能互看，
     * 本剧自身的过滤放在 findSiblingSeasons 输出时做。
     */
    private void harvestSeasons(Map<Integer, Drama> picked, List<Drama> batch, String baseKey,
                                String unit) {
        for (Drama d : batch) {
            if (d == null || d.id == null || d.id.isEmpty()) continue;
            String[] q = parseSeason(d.title);
            if (!normTitle(q[0]).equals(baseKey)) continue;
            int s = Integer.parseInt(q[1]);
            if (s <= 0) {
                // 无后缀：只有片名完全等于基础名才算第 1 季（否则是同前缀的别的剧）
                if (!normTitle(d.title).equals(baseKey)) continue;
                s = 1;
            } else if (!unit.isEmpty() && !unit.equals(q[2])) {
                continue;                                // 季/部不混
            }
            putBest(picked, d);
        }
    }

    /** 同季号保留字段更完整的一条。 */
    private static void putBest(Map<Integer, Drama> picked, Drama d) {
        if (d == null || d.id == null || d.id.isEmpty()) return;
        Integer season = null;
        String[] q = parseSeason(d.title);
        int s = Integer.parseInt(q[1]);
        if (s == 0) season = 1;
        else if (s > 0) season = s;
        if (season == null) return;
        Drama old = picked.get(season);
        if (old == null || score(d) > score(old)) picked.put(season, d);
    }

    /**
     * 详情页「相关推荐」。网页详情页虽然有 {@code recommendations} 字段，但 SSR
     * 实测恒为空对象、也没有独立的推荐接口可调，所以这里用<b>建议接口</b>按
     * 「基础名 → 全名 → 前 4 字」逐级查询兜底：召回的本身就是标题相近的剧，
     * 语义上等价于「相关」。排除本剧自身与同系列其它季（它们已在「同系列剧集」
     * 里单独展示，重复出现很怪）。最多 {@link #DETAIL_RELATED_MAX} 条，IO 线程调用。
     */
    public List<Drama> findRelated(String title, String excludeId) {
        List<Drama> out = new ArrayList<>();
        String t = title == null ? "" : title.trim();
        if (t.isEmpty()) return out;
        String[] ps = parseSeason(t);
        String base = ps[0];
        String baseKey = normTitle(base);

        Set<String> queries = new LinkedHashSet<>();
        if (!base.isEmpty() && !base.equals(t)) queries.add(base);
        queries.add(t);
        if (t.length() > 4) queries.add(t.substring(0, 4));

        Set<String> seen = new HashSet<>();
        String selfKey = normTitle(t);
        for (String q : queries) {
            if (out.size() >= DETAIL_RELATED_MAX) break;
            try {
                for (Drama d : fetchSuggestDramas(q, 30)) {
                    if (out.size() >= DETAIL_RELATED_MAX) break;
                    if (d.id == null || d.id.isEmpty() || !seen.add(d.id)) continue;
                    if (d.id.equals(excludeId)) continue;                 // 本剧自身
                    if (normTitle(d.title).equals(selfKey)) continue;      // 同名条目
                    // 同系列兄弟季已在「同系列剧集」区块展示，这里跳过
                    if (!baseKey.isEmpty()
                            && normTitle(parseSeason(d.title)[0]).equals(baseKey)) continue;
                    out.add(d);
                }
            } catch (Exception e) {
                AppLog.INSTANCE.d(TAG, "findRelated q=" + q + " 失败 " + e.getMessage());
            }
        }
        AppLog.INSTANCE.d(TAG, "findRelated title=" + t + " → " + out.size() + " 条");
        return out;
    }

    /**
     * 识别结果里的「同系列多季」剧集，对缺失的季数用官方全库搜索逐季并行补齐
     * （复用 {@link #probeSeason}/{@link #probeSeasons} 机制，与详情页同款）。
     *
     * <p>为什么不能用建议接口：它的索引缺季词条（实测「…凶万倍」只有 S1/S2，
     * S3/S4 连词条都没有），只能靠官方全库搜索按「基础名＋第N季/部」全名命中。
     * 向下补齐 {@link #DETAIL_SEASON_LOOKBACK} 以内的缺号，向上按批探到整批
     * 0 命中为止（最多 {@link #DETAIL_SEASON_MAX_BATCH} 批）。IO 线程调用。
     */
    private void completeSeasons(String keyword, List<Drama> merged, Map<String, Integer> byId,
                                 Set<String> idSeen) {
        // 关键词本身已带季/部标记时不做补全
        if (seasonOf(keyword) > 0) return;

        Map<String, List<Drama>> groups = new LinkedHashMap<>();
        for (Drama d : merged) {
            String[] ps = parseSeason(d.title);
            int season = Integer.parseInt(ps[1]);
            String base = ps[0];
            String unit = ps[2];
            if (season <= 0) continue;
            String key = normTitle(base) + "#" + unit;
            if (!key.contains(normTitle(keyword))) continue;
            List<Drama> g = groups.get(key);
            if (g == null) {
                g = new ArrayList<>();
                groups.put(key, g);
            }
            g.add(d);
        }
        if (groups.isEmpty()) return;

        for (Map.Entry<String, List<Drama>> e : groups.entrySet()) {
            String unit = e.getKey().substring(e.getKey().lastIndexOf('#') + 1);
            String base = parseSeason(e.getValue().get(0).title)[0];
            String baseKey = normTitle(base);
            Set<Integer> known = new HashSet<>();
            int max = 0;
            for (Drama d : e.getValue()) {
                int s = seasonOf(d.title);
                if (s > 0) {
                    known.add(s);
                    if (s > max) max = s;
                }
            }
            if (max <= 0) continue;

            ExecutorService pool = Executors.newFixedThreadPool(DETAIL_SEASON_PARALLEL);
            try {
                // 向下补齐已见最大季以内的缺号（含第 1 季，probeSeason 会先按裸基础名查）
                Set<Integer> down = new LinkedHashSet<>();
                for (int s = Math.max(1, max - DETAIL_SEASON_LOOKBACK); s <= max; s++) {
                    if (!known.contains(s)) down.add(s);
                }
                if (!down.isEmpty()) {
                    List<Drama> hits = probeSeasons(pool, base, unit, baseKey, null, down);
                    if (!hits.isEmpty()) mergeDramas(merged, byId, idSeen, hits);
                }

                // 向上按批探，整批 0 命中即停（防个别季索引缺词导致误判到头）
                int from = max + 1;
                for (int b = 0; b < DETAIL_SEASON_MAX_BATCH; b++) {
                    Set<Integer> batch = new LinkedHashSet<>();
                    for (int i = 0; i < DETAIL_SEASON_BATCH; i++) {
                        int s = from + i;
                        if (s > SEARCH_SEASON_MAX) break;
                        batch.add(s);
                    }
                    if (batch.isEmpty()) break;
                    List<Drama> hits = probeSeasons(pool, base, unit, baseKey, null, batch);
                    if (hits.isEmpty()) break;
                    mergeDramas(merged, byId, idSeen, hits);
                    from += DETAIL_SEASON_BATCH;
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    /** 取季/部编号（无标记返回 0）。 */
    private static int seasonOf(String title) {
        try {
            return Integer.parseInt(parseSeason(title)[1]);
        } catch (Exception e) {
            return 0;
        }
    }

    /** 解析「第N季/第N部」：返回 [基础名, 季数, 单位]；无标记时季数为 0。 */
    static String[] parseSeason(String title) {
        String t = title == null ? "" : title.trim();
        Matcher m = SEASON_MARK.matcher(t);
        if (!m.find()) return new String[]{t, "0", ""};
        String base = t.substring(0, m.start());
        // 去掉尾部的分隔符/空白
        while (base.length() > 0) {
            char c = base.charAt(base.length() - 1);
            if (Character.isWhitespace(c) || c == '-' || c == '：' || c == ':' || c == '《'
                    || c == '·' || c == '_') {
                base = base.substring(0, base.length() - 1);
            } else {
                break;
            }
        }
        int n = chineseOrArabic(m.group(1));
        String unit = m.group(2);
        if (base.isEmpty() || n < 1 || n > SEARCH_SEASON_MAX) {
            return new String[]{t, "0", ""};
        }
        return new String[]{base, String.valueOf(n), unit};
    }

    /** 归一化标题用于比较：全角转半角、去空白与常见标点、转小写。 */
    private static String normTitle(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0xFF01 && c <= 0xFF5E) c = (char) (c - 0xFEE0); // 全角→半角
            if (c == 0x3000) c = ' ';
            if (Character.isWhitespace(c) || c == '《' || c == '》' || c == '·' || c == '_'
                    || c == '-' || c == '：' || c == ':' || c == '，' || c == ',' || c == '！'
                    || c == '!' || c == '？' || c == '?' || c == '"' || c == '\'' || c == '“'
                    || c == '”' || c == '‘' || c == '’') {
                continue;
            }
            sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    /**
     * 中文数字 / 阿拉伯数字 → int；失败返回 0。
     *
     * 两处坑（都有回归用例覆盖）：
     * 1) 不能用 "零〇一二…".indexOf(c) 取位——「〇」与「零」都表示 0，会让「一」落到
     *    索引 2，季数整体偏移一位（曾把「第一季」解析成第 2 季）。
     * 2) 复合数字必须区分「待定数字 digit」与「累计值 number」：遇到十/百时执行
     *    number += max(digit,1) * 单位 并清空 digit。若写成 value = value*10+d，
     *    则「十四」会算成 104、「第十二季」会算成第 102 季。
     */
    private static int chineseOrArabic(String label) {
        if (label == null || label.isEmpty()) return 0;
        try {
            return Integer.parseInt(label);
        } catch (Exception ignored) {
        }
        int digit = 0, number = 0, previous = 1000;
        for (int i = 0; i < label.length(); i++) {
            char c = label.charAt(i);
            int d = digitOf(c);
            if (d >= 0) {
                digit = digit * 10 + d;
                if (digit > SEARCH_SEASON_MAX) return 0;
                continue;
            }
            int unit;
            if (c == '百') unit = 100;
            else if (c == '十') unit = 10;
            else return 0;
            if (unit >= previous || digit > 9) return 0;
            number += Math.max(digit, 1) * unit;
            if (number > SEARCH_SEASON_MAX) return 0;
            digit = 0;
            previous = unit;
        }
        number += digit;
        return number > SEARCH_SEASON_MAX ? 0 : number;
    }

    /** 单个中文数字字符 → 数值（含全角数字）；非数字返回 -1。 */
    private static int digitOf(char c) {
        switch (c) {
            case '零': case '〇': return 0;
            case '一': return 1;
            case '二': case '两': case '兩': return 2;
            case '三': return 3;
            case '四': return 4;
            case '五': return 5;
            case '六': return 6;
            case '七': return 7;
            case '八': return 8;
            case '九': return 9;
            default: break;
        }
        if (c >= '０' && c <= '９') return c - '０';
        return -1;
    }

    /** 1~200 的阿拉伯数字 → 中文数字（用于变体查询）。 */
    private static String chineseNum(int n) {
        if (n < 1 || n > SEARCH_SEASON_MAX) return String.valueOf(n);
        final char[] d = "零一二三四五六七八九".toCharArray();
        if (n < 10) return String.valueOf(d[n]);
        if (n < 20) return "十" + (n % 10 == 0 ? "" : String.valueOf(d[n % 10]));
        if (n < 100) {
            return String.valueOf(d[n / 10]) + "十" + (n % 10 == 0 ? "" : String.valueOf(d[n % 10]));
        }
        StringBuilder sb = new StringBuilder();
        sb.append(d[n / 100]).append('百');
        int rest = n % 100;
        if (rest == 0) return sb.toString();
        if (rest < 10) sb.append('零');
        else if (rest < 20) sb.append('一');
        sb.append(chineseNum(rest));
        return sb.toString();
    }

    /**
     * 结果排序：先按与关键词的匹配度（完全相等 &gt; 前缀 &gt; 包含 &gt; 同系列 &gt; 其它），
     * 再按（系列基础名 → 单位 → 季数 → series_id）的词典序排列，
     * 保证多季剧聚簇且按季序展示。
     *
     * 注意：比较器必须是严格全序（词典序键保证这一点）。不能写成「同系列按季数比、
     * 跨系列按 id 比」——两种键可能冲突破坏传递性（例：A系列s1(id=9) &lt; A系列s2(id=5)，
     * 但 s2(id=5) &lt; 其它(id=7) &lt; s1(id=9)），元素多于 32 个时 TimSort 可能抛
     * IllegalArgumentException（被 catch 后静默放弃排序）。
     */
    private static void sortSearchResult(List<Drama> list, String keyword) {
        final String q = normTitle(keyword);
        try {
            Collections.sort(list, new Comparator<Drama>() {
                @Override
                public int compare(Drama a, Drama b) {
                    int ra = matchRank(a.title, q), rb = matchRank(b.title, q);
                    if (ra != rb) return ra < rb ? -1 : 1;

                    String[] pa = parseSeason(a.title), pb = parseSeason(b.title);
                    int baseCmp = normTitle(pa[0]).compareTo(normTitle(pb[0]));
                    if (baseCmp != 0) return baseCmp;
                    int unitCmp = pa[2].compareTo(pb[2]);
                    if (unitCmp != 0) return unitCmp;
                    int sa = Integer.parseInt(pa[1]), sb = Integer.parseInt(pb[1]);
                    if (sa != sb) return sa < sb ? -1 : 1;
                    String ia = a.id == null ? "" : a.id;
                    String ib = b.id == null ? "" : b.id;
                    return ia.compareTo(ib);
                }
            });
        } catch (Exception ignored) {
            // 排序失败保持原序
        }
    }

    private static int matchRank(String title, String q) {
        String t = normTitle(title);
        if (q.isEmpty()) return 4;
        if (t.equals(q)) return 0;
        if (t.startsWith(q)) return 1;
        if (t.contains(q)) return 2;
        String[] ps = parseSeason(title);
        if (ps != null && !normTitle(ps[0]).isEmpty() && normTitle(ps[0]).contains(q)) return 3;
        return 4;
    }


    /* ==================== App 版请求执行 ==================== */

    private JSONObject appPost(String path, String jsonBody) throws Exception {
        return appPost(path, jsonBody, false);
    }

    /** @param comment 评论（弹幕）接口使用专用评论签名 */
    private JSONObject appPost(String path, String jsonBody, boolean comment) throws Exception {
        return appPost(path, jsonBody, comment,
                System.currentTimeMillis() + APP_CHANNEL_BUDGET_MS);
    }

    /**
     * 带预算的 App POST。取流主链路必须用它：本方法内部最坏
     * {@code attemptCount × (EMPTY_BODY_RETRIES + 1)} = 6×2 = 12 个 HTTP，
     * 裸 client 单请求最坏 28s，整跳最坏可达 5 分钟以上。
     *
     * @param deadline 调用方整条通道的总预算截止时刻；耗尽即放弃剩余域名
     */
    private JSONObject appPost(String path, String jsonBody, boolean comment, long deadline)
            throws Exception {
        // 内容接口的门槛是 X-Argus（已由 SignedRequest 处理），身份不是必需；
        // 但取流 video_model/v1 必须用注册过的 device_id+install_id，所以仍在这里兜一次注册。
        try {
            DeviceRegister.ensureRegistered(client);
        } catch (Exception e) {
            AppLog.INSTANCE.e(TAG, "注册兜底失败（继续请求）", e);
        }
        byte[] body = jsonBody.getBytes(UTF8);
        int attemptCount = Math.min(APP_HOST_ATTEMPTS, HostPool.size());
        int start = HostPool.currentIndex();
        Exception lastError = null;
        boolean budgetStopped = false;
        for (int i = 0; i < attemptCount; i++) {
            if (budgetExhausted(deadline, LEGACY_PHASE_MIN_MS, "appPost " + path)) {
                budgetStopped = true;
                break;
            }
            String host = HostPool.at(start + i);

            // 同一域名内先按 EMPTY_BODY_RETRIES 重试「200 空 body」——
            // 该现象实测是**瞬时的**（同域名再发一次往往就有数据），
            // 直接换域名会白白浪费一个候选位。
            for (int r = 0; r <= EMPTY_BODY_RETRIES; r++) {
                SignedRequest req = new SignedRequest(path, body, comment, host);
                String sig = req.headers.get("X-Argus");
                AppLog.INSTANCE.setLastGorgon(sig != null ? sig : req.headers.get("X-Gorgon"));
                AppLog.INSTANCE.d(TAG, "POST " + req.url);

                Request.Builder rb = new Request.Builder().url(req.url);
                for (Map.Entry<String, String> e : req.headers.entrySet()) {
                    rb.header(e.getKey(), e.getValue());
                }
                rb.post(RequestBody.create(JSON_TYPE, body));
                // P0：播放类请求计入一次取流的 HG_PLAY_MAX_REQUESTS 硬闸；
                // 内容/评论等接口不在取流上下文（ThreadLocal 为空），这里自动是空操作。
                hgPlayReqTake("appPost:" + path);

                try (Response resp = client.newCall(rb.build()).execute()) {
                    int code = resp.code();
                    byte[] bytes = resp.body() == null ? new byte[0] : resp.body().bytes();
                    // 手写 accept-encoding 的路径拿不到 OkHttp 透明解压，这里按 magic 兜一次。
                    bytes = maybeGunzip(bytes);
                    String text = new String(bytes, UTF8);
                    AppLog.INSTANCE.d(TAG, "POST " + path + " -> HTTP " + code
                            + " host=" + req.baseUrl
                            + " body=" + (text.length() > 400 ? text.substring(0, 400) : text));
                    if (code != 200) {
                        lastError = new Exception("HG App 接口 HTTP " + code);
                        break; // 该域名 HTTP 层不可用，换域名
                    }
                    if (text.isEmpty()) {
                        // 200 但空体：先在本域名重试，仍空才放弃该域名
                        lastError = new Exception("HG App 接口未返回有效数据");
                        if (r < EMPTY_BODY_RETRIES) continue;
                        break;
                    }
                    JSONObject json = new JSONObject(text);
                    int bizCode = json.optInt("code", 0);
                    if (bizCode != 0) {
                        // 业务码非 0（限流/后端异常）：换域名再试，视为该域名不可用。
                        // P0 计数修正：播放类 /novel/player/ 接口用 V1BizException 归类，
                        // 让 fetchVideoModel 计 bizerror（不再算网络错误）；内容/评论等路径保持原异常文本。
                        lastError = path != null && path.startsWith("/novel/player/")
                                ? new V1BizException(bizCode)
                                : new Exception("HG App 接口业务码 " + bizCode);
                        break;
                    }
                    HostPool.reportSuccess(host);
                    return json;
                } catch (Exception e) {
                    AppLog.INSTANCE.e(TAG, "POST " + path + " 失败 host=" + host, e);
                    lastError = e;
                    break; // 连接/解析异常：换域名
                }
            }
            // 走到这里说明该域名本次不可用：推进游标，避免下个请求又从它开始重撞
            HostPool.reportFailure(host);
        }
        if (budgetStopped) {
            // P0 计数修正：预算不足导致「请求没发出去」单独归类，不能落进下面的
            // 「全部域名均失败」按网络/空体处理（修前就是这么把预算 null 记成空体的）。
            AppLog.INSTANCE.e(TAG, "HG_BUDGET appPost 预算耗尽，跳过剩余域名 path=" + path
                    + " reqs=" + hgPlayReqCount(), null);
            // 只有取流上下文里的 appPost 才改用 HgBudgetSkipException（让 fetch 计 skipped_budget）；
            // 内容/评论等非取流调用保持原失败语义，避免把修复外溢到其它接口。
            if (HG_PLAY_ACTIVE.get() != null && HG_PLAY_REQ.get() != null) {
                throw new HgBudgetSkipException("appPost " + path);
            }
        }
        AppLog.INSTANCE.e(TAG, "POST " + path + " 全部 " + attemptCount + " 个域名均失败", lastError);
        throw lastError != null ? lastError : new Exception("HG App 接口不可用");
    }

    /**
     * App 版 GET（参数在 query 上，无 body；签名与 POST 同源）。域名池/重试策略与
     * {@link #appPost(String, String, boolean)} 完全一致。
     *
     * @param pathAndQuery 已带 query 的路径，如 {@code /reading/bookapi/search/tab/v/?query=xx}
     */
    private JSONObject appGet(String pathAndQuery) throws Exception {
        try {
            DeviceRegister.ensureRegistered(client);
        } catch (Exception e) {
            AppLog.INSTANCE.e(TAG, "注册兜底失败（继续请求）", e);
        }
        int attemptCount = Math.min(APP_HOST_ATTEMPTS, HostPool.size());
        int start = HostPool.currentIndex();
        Exception lastError = null;
        for (int i = 0; i < attemptCount; i++) {
            String host = HostPool.at(start + i);
            for (int r = 0; r <= EMPTY_BODY_RETRIES; r++) {
                SignedRequest req = new SignedRequest(pathAndQuery, new byte[0], false, host);
                String sig = req.headers.get("X-Argus");
                AppLog.INSTANCE.setLastGorgon(sig != null ? sig : req.headers.get("X-Gorgon"));
                AppLog.INSTANCE.d(TAG, "GET " + req.url);

                Request.Builder rb = new Request.Builder().url(req.url);
                for (Map.Entry<String, String> e : req.headers.entrySet()) {
                    rb.header(e.getKey(), e.getValue());
                }

                try (Response resp = client.newCall(rb.build()).execute()) {
                    int code = resp.code();
                    byte[] bytes = resp.body() == null ? new byte[0] : resp.body().bytes();
                    // 手写 accept-encoding 的路径拿不到 OkHttp 透明解压，这里按 magic 兜一次。
                    bytes = maybeGunzip(bytes);
                    String text = new String(bytes, UTF8);
                    AppLog.INSTANCE.d(TAG, "GET " + pathAndQuery + " -> HTTP " + code
                            + " host=" + req.baseUrl
                            + " body=" + (text.length() > 400 ? text.substring(0, 400) : text));
                    if (code != 200) {
                        lastError = new Exception("HG App 接口 HTTP " + code);
                        break; // 该域名 HTTP 层不可用，换域名
                    }
                    if (text.isEmpty()) {
                        lastError = new Exception("HG App 接口未返回有效数据");
                        if (r < EMPTY_BODY_RETRIES) continue;
                        break;
                    }
                    JSONObject json = new JSONObject(text);
                    int bizCode = json.optInt("code", 0);
                    if (bizCode != 0) {
                        lastError = new Exception("HG App 接口业务码 " + bizCode);
                        break;
                    }
                    HostPool.reportSuccess(host);
                    return json;
                } catch (Exception e) {
                    AppLog.INSTANCE.e(TAG, "GET " + pathAndQuery + " 失败 host=" + host, e);
                    lastError = e;
                    break; // 连接/解析异常：换域名
                }
            }
            HostPool.reportFailure(host);
        }
        AppLog.INSTANCE.e(TAG, "GET " + pathAndQuery + " 全部 " + attemptCount + " 个域名均失败", lastError);
        throw lastError != null ? lastError : new Exception("HG App 接口不可用");
    }

    /* ==================== 网页版请求执行（搜索） ==================== */

    /**
     * 网页版页面 → {@code _ROUTER_DATA}。除 {@link #getText(String)} 的传输层重试外，
     * 这里再做一次「解析级」重试：CDN 偶发返回被截断/换壳的 HTML（日志里的
     * 「HG页面结构异常」），重新抓一次通常就好了。
     */
    private JSONObject fetchRouterData(String url) throws Exception {
        return fetchRouterData(url, webClient);
    }

    /** 同上，可指定客户端（搜索页用短超时的 {@link #searchClient}）。 */
    private JSONObject fetchRouterData(String url, OkHttpClient http) throws Exception {
        return fetchRouterData(url, http, WEB_UA);
    }

    /** 同上，并指定 User-Agent（详情页要用桌面 UA 才拿得到 5 集配额）。 */
    private JSONObject fetchRouterData(String url, OkHttpClient http, String ua) throws Exception {
        Exception lastError = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(WEB_RETRY_BACKOFF_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try {
                String html = getText(url, http, ua);
                if (html == null || html.isEmpty()) {
                    throw new Exception("HG接口无响应");
                }
                String json = extractRouterData(html);
                if (json == null) {
                    throw new Exception("HG页面结构异常");
                }
                return new JSONObject(json);
            } catch (Exception e) {
                lastError = e;
                AppLog.INSTANCE.d(TAG, "页面解析失败 第" + (attempt + 1) + "次 url=" + url
                        + " err=" + e.getMessage());
            }
        }
        throw lastError != null ? lastError : new Exception("HG页面不可用");
    }

    /**
     * 网页版 GET（榜单 / 搜索 / 网页详情共用出口）。
     *
     * <p><b>必须带重试</b>：h\u006fnggu\u006fd\u0075anju.c\u006fm 底层是同一个字节 CDN，实测单次成功率
     * 只有约六成（偶发连接超时、5xx）。此前只有一次机会，失败直接把异常抛给 UI——
     * 这正是用户反馈「榜单要刷新好几次才刷得出来」的真因（日志里 hot-drama page=1
     * 被连续请求 5 次，间隔 2~3 秒，是用户手动按了 5 次，而非程序重试）。
     *
     * <p>重试按 {@code WEB_RETRY_BACKOFF_MS × n} 退避，3 次可把成功率推到 95% 以上；
     * 全部失败仍抛最后一次异常，行为对调用方不变。
     */
    private String getText(String url) throws Exception {
        return getText(url, webClient);
    }

    /** 同上，可指定客户端（搜索用 {@link #searchClient}，单次封顶 5s）。 */
    private String getText(String url, OkHttpClient http) throws Exception {
        return getText(url, http, WEB_UA);
    }

    /** 同上，并指定 User-Agent（网页详情用桌面 UA 换更高的免费集配额）。 */
    private String getText(String url, OkHttpClient http, String ua) throws Exception {
        Exception lastError = null;
        for (int attempt = 0; attempt < WEB_ATTEMPTS; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(WEB_RETRY_BACKOFF_MS * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try {
                Request.Builder rb = new Request.Builder().url(url)
                        .header("User-Agent", ua)
                        .header("Referer", EndpointConfig.INSTANCE.webBase() + "/")
                        .header("Accept-Language", "zh-CN,zh;q=0.9");
                try (Response resp = http.newCall(rb.build()).execute()) {
                    if (!resp.isSuccessful()) {
                        lastError = new Exception("HG接口 HTTP " + resp.code());
                        AppLog.INSTANCE.d(TAG, "GET 失败 第" + (attempt + 1) + "次 HTTP "
                                + resp.code() + " url=" + url);
                        continue;
                    }
                    byte[] bytes = resp.body() == null ? new byte[0] : resp.body().bytes();
                    // 手写 accept-encoding 的路径拿不到 OkHttp 透明解压，这里按 magic 兜一次。
                    bytes = maybeGunzip(bytes);
                    String text = new String(bytes, UTF8);
                    if (text.isEmpty()) {
                        lastError = new Exception("HG接口无响应");
                        AppLog.INSTANCE.d(TAG, "GET 失败 第" + (attempt + 1) + "次 空响应 url=" + url);
                        continue;
                    }
                    return text;
                }
            } catch (Exception e) {
                lastError = e;
                AppLog.INSTANCE.e(TAG, "GET 失败 第" + (attempt + 1) + "次 url=" + url, e);
            }
        }
        throw lastError != null ? lastError : new Exception("HG接口不可用");
    }

    /* ==================== 解析辅助 ==================== */

    private Drama parseDrama(JSONObject vd, JSONObject m) {
        if (vd == null || vd.length() == 0) vd = m;
        if (vd == null) return null;

        String id = firstNonEmpty(
                optText(vd, "series_id_str"), optText(vd, "series_id"), optText(vd, "keyword"),
                optText(m, "series_id_str"), optText(m, "series_id"), optText(m, "keyword"));
        if (id.isEmpty()) return null;

        String title = firstNonEmpty(
                optText(vd, "series_title"), optText(vd, "series_name"), optText(vd, "title"),
                optText(m, "series_name"), optText(m, "name"), id);
        String cover = firstNonEmpty(optText(vd, "series_cover"), optText(vd, "cover"),
                optText(m, "series_cover"));
        String intro = firstNonEmpty(optText(vd, "series_intro"), optText(vd, "video_desc"),
                optText(m, "series_intro"));
        String count = firstNonEmpty(optText(vd, "episode_cnt"), optText(m, "episode_cnt"));
        String remark = firstNonEmpty(optText(vd, "episode_right_text"),
                optText(m, "episode_right_text"));
        // 数据源偶发集数字段为 0（文案「全0集」），与详情页真实集数冲突（QA Bug-02）。
        // 0 集无意义，宁可留空也不展示错误数据；remark 失效但有有效集数时用「共N集」重建。
        if (isZeroCount(count)) count = "";
        if (isZeroCountRemark(remark)) remark = "";
        if (remark.isEmpty() && !count.isEmpty()) {
            remark = "共" + count + "集";
        }

        List<String> tags = new ArrayList<>();
        JSONArray tagArr = vd.optJSONArray("tags");
        if (tagArr != null) {
            for (int i = 0; i < tagArr.length(); i++) {
                addTag(tags, tagArr.optString(i));
            }
        }
        JSONArray catList = vd.optJSONArray("category_list");
        if (catList != null) {
            for (int i = 0; i < catList.length(); i++) {
                addTag(tags, optText(catList.optJSONObject(i), "name"));
            }
        }
        String schema = optText(vd, "category_schema");
        if (!schema.isEmpty()) {
            try {
                JSONArray arr = new JSONArray(schema);
                for (int i = 0; i < arr.length(); i++) {
                    addTag(tags, optText(arr.optJSONObject(i), "name"));
                }
            } catch (Exception ignored) {
            }
        }
        addTag(tags, firstNonEmpty(optText(vd, "category_name"),
                optText(vd, "categoryName"), optText(vd, "category")));

        return new Drama(id, title, cover, intro, count, remark, tags);
    }

    private static void addTag(List<String> tags, String tag) {
        if (tag == null) return;
        tag = tag.trim();
        if (tag.isEmpty()) return;
        for (String t : tags) {
            if (t.equals(tag)) return;
        }
        tags.add(tag);
    }

    /** 集数字段是否为无效的 0（数据源偶发返回「0」，见 QA Bug-02）。 */
    private static boolean isZeroCount(String count) {
        if (count == null || count.isEmpty()) return false;
        try {
            return Integer.parseInt(count.trim()) <= 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** 集数文案是否为「全0集 / 共0集 / 更新至0集」这类无效值。 */
    private static boolean isZeroCountRemark(String remark) {
        if (remark == null || remark.isEmpty()) return false;
        return ZERO_COUNT_REMARK.matcher(remark).find();
    }

    /** video_model.video_list 可能是对象（按清晰度 key）或数组，统一转成变体列表。 */
    private static List<JSONObject> videoListVariants(JSONObject model) {
        List<JSONObject> variants = new ArrayList<>();
        Object vl = model == null ? null : model.opt("video_list");
        if (vl instanceof JSONArray) {
            JSONArray arr = (JSONArray) vl;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) variants.add(o);
            }
        } else if (vl instanceof JSONObject) {
            JSONObject map = (JSONObject) vl;
            JSONArray names = map.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    JSONObject o = map.optJSONObject(names.optString(i));
                    if (o != null) variants.add(o);
                }
            }
        }
        return variants;
    }

    /** 取清晰度高度：优先 definition 内数字，其次 vheight。 */
    private static int definitionHeight(JSONObject meta) {
        if (meta == null) return 0;
        String def = optText(meta, "definition");
        Matcher mm = Pattern.compile("\\d+").matcher(def);
        if (mm.find()) {
            try {
                int h = Integer.parseInt(mm.group());
                if (h > 0) return h;
            } catch (NumberFormatException ignored) {
            }
        }
        return meta.optInt("vheight", 0);
    }

    /** 判断变体是否 CENC 加密：对齐 Go 的 spade_a 非空 || encrypt==true || cenc-aes-ctr。 */
    private static boolean isEncrypted(JSONObject encryption) {
        if (encryption == null || encryption.length() == 0) return false;
        String spade = encryption.optString("spade_a", "");
        boolean encrypt = encryption.optBoolean("encrypt", false);
        String method = encryption.optString("encryption_method", "");
        return !spade.isEmpty() || encrypt || "cenc-aes-ctr".equals(method);
    }

    /** 从变体对象按顺序扫描多地址字段，扁平化 + 去重 + Base64 兜底。 */
    private static List<String> extractMediaAddresses(JSONObject info) {
        Set<String> seen = new LinkedHashSet<>();
        String[] keys = {"main_url", "backup_url", "backup_url_1",
                "backup_url_2", "backup_urls", "url_list"};
        for (String key : keys) {
            collectAddresses(info == null ? null : info.opt(key), seen);
        }
        return new ArrayList<>(seen);
    }

    private static void collectAddresses(Object value, Set<String> out) {
        if (value == null || value == JSONObject.NULL) return;
        if (value instanceof JSONArray) {
            JSONArray arr = (JSONArray) value;
            for (int i = 0; i < arr.length(); i++) {
                collectAddresses(arr.opt(i), out);
            }
            return;
        }
        String s = valueToString(value).trim();
        if (s.isEmpty() || s.length() > 8192) return;
        if (!isHttpMediaUrl(s)) {
            String decoded = decodeBase64(s).trim();
            if (decoded.isEmpty()) return;
            s = decoded;
        }
        if (isHttpMediaUrl(s)) out.add(s);
    }

    private static boolean isHttpMediaUrl(String s) {
        if (!s.startsWith("http://") && !s.startsWith("https://")) return false;
        try {
            URL u = new URL(s);
            String host = u.getHost();
            if (host == null || host.isEmpty()) return false;
            String userInfo = u.getUserInfo();
            return userInfo == null || userInfo.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    private static String decodeBase64(String s) {
        try {
            byte[] b = Base64.decode(s, Base64.NO_WRAP);
            if (b != null && b.length > 0) return new String(b, UTF8);
        } catch (Exception ignored) {
        }
        try {
            String padded = s.trim();
            int rem = padded.length() % 4;
            if (rem != 0) {
                StringBuilder sb = new StringBuilder(padded);
                for (int i = 0; i < 4 - rem; i++) sb.append('=');
                padded = sb.toString();
            }
            byte[] b = Base64.decode(padded, Base64.NO_WRAP);
            if (b != null && b.length > 0) return new String(b, UTF8);
        } catch (Exception ignored) {
        }
        return "";
    }

    /** 从 HTML 中提取 _ROUTER_DATA 的 JSON 子串 */
    private static String extractRouterData(String html) {
        Matcher m = ROUTER_DATA.matcher(html);
        if (!m.find()) return null;
        int start = m.end();
        int brace = html.indexOf('{', start);
        if (brace < 0) return null;
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = brace; i < html.length(); i++) {
            char c = html.charAt(i);
            if (inString) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
            } else {
                if (c == '"') inString = true;
                else if (c == '{') depth++;
                else if (c == '}') {
                    depth--;
                    if (depth == 0) return html.substring(brace, i + 1);
                }
            }
        }
        return null;
    }

    /** 定位 loaderData 下第一个非空 page 对象。name 末尾的 $ 是字面量 key，前缀匹配时去掉 $。 */
    private static JSONObject findLoaderPage(JSONObject root, String... names) {
        JSONObject loader = root == null ? null : root.optJSONObject("loaderData");
        if (loader == null) return null;
        for (String n : names) {
            JSONObject page = loader.optJSONObject(n);
            if (page != null && page.length() > 0) return page;
        }
        JSONArray keys = loader.names();
        if (keys != null) {
            for (int i = 0; i < keys.length(); i++) {
                String key = keys.optString(i);
                if (key == null) continue;
                for (String n : names) {
                    String prefix = n.endsWith("$") ? n.substring(0, n.length() - 1) : n;
                    if (!prefix.isEmpty() && key.startsWith(prefix)) {
                        JSONObject page = loader.optJSONObject(key);
                        if (page != null && page.length() > 0) return page;
                    }
                }
            }
        }
        return null;
    }

    /* ==================== 弹幕解析辅助 ==================== */

    private static final int MAX_COMMENT_ID_LEN = 120;

    /** 弹幕时间窗口长度，需与 PlayerActivity.DANMAKU_WINDOW_MS 保持一致。 */
    private static final long WINDOW_MS = 30000L;

    private static final Pattern DANMAKU_EMOJI_PATTERN = Pattern.compile("\\[[^\\[\\]\\s]{1,10}\\]");

    private static final Map<String, String> DANMAKU_EMOJI = danmakuEmojiMap();

    private static Map<String, String> danmakuEmojiMap() {
        Map<String, String> m = new HashMap<>();
        m.put("[笑哭]", "😂");   m.put("[大笑]", "😆");   m.put("[微笑]", "🙂");
        m.put("[呲牙]", "😁");   m.put("[偷笑]", "🤭");   m.put("[捂脸]", "🤦");
        m.put("[害羞]", "😊");   m.put("[调皮]", "😜");   m.put("[爱慕]", "😍");
        m.put("[色]", "😍");     m.put("[酷]", "😎");     m.put("[白眼]", "🙄");
        m.put("[抠鼻]", "🤨");   m.put("[鄙视]", "😒");   m.put("[思考]", "🤔");
        m.put("[什么]", "🤔");   m.put("[惊讶]", "😲");   m.put("[尴尬]", "😅");
        m.put("[汗]", "😅");     m.put("[闭嘴]", "🤐");   m.put("[嘘]", "🤫");
        m.put("[困]", "😴");     m.put("[睡]", "😴");     m.put("[哈欠]", "🥱");
        m.put("[流泪]", "😢");   m.put("[大哭]", "😭");   m.put("[委屈]", "🥺");
        m.put("[可怜]", "🥺");   m.put("[没看够]", "🥺"); m.put("[抓狂]", "😫");
        m.put("[发怒]", "😡");   m.put("[吐]", "🤮");     m.put("[打脸]", "🤦");
        m.put("[灵光一闪]", "💡"); m.put("[赞]", "👍");  m.put("[强]", "👍");
        m.put("[给力]", "👍");   m.put("[弱]", "👎");     m.put("[鼓掌]", "👏");
        m.put("[ok]", "👌");     m.put("[胜利]", "✌️");  m.put("[耶]", "✌️");
        m.put("[奋斗]", "💪");   m.put("[加油]", "💪");   m.put("[威武]", "💪");
        m.put("[抱抱]", "🤗");   m.put("[比心]", "🫰");   m.put("[心]", "❤️");
        m.put("[爱心]", "❤️");   m.put("[送花]", "🌹");   m.put("[玫瑰]", "🌹");
        m.put("[鲜花]", "💐");   m.put("[钱]", "💰");     m.put("[狗头]", "🐶");
        m.put("[doge]", "🐶");
        return m;
    }

    private static String expandDanmakuEmoji(String text) {
        if (text == null || text.indexOf('[') < 0) return text;
        Matcher mm = DANMAKU_EMOJI_PATTERN.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (mm.find()) {
            String key = mm.group();
            String rep = DANMAKU_EMOJI.get(key);
            mm.appendReplacement(sb, Matcher.quoteReplacement(rep != null ? rep : key));
        }
        mm.appendTail(sb);
        return sb.toString();
    }

    private static String cleanDanmakuText(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) sb.append(' ');
            else sb.append(c);
        }
        String t = sb.toString().trim();
        if (t.length() > 100) t = t.substring(0, 100) + "…";
        return t;
    }

    private static long parseLongStr(String s) {
        if (s == null) return -1L;
        s = s.trim();
        if (s.isEmpty()) return -1L;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    /* ==================== 工具 ==================== */

    private static String optText(JSONObject o, String key) {
        if (o == null) return "";
        return valueToString(o.opt(key));
    }

    private static String valueToString(Object v) {
        if (v == null || v == JSONObject.NULL) return "";
        if (v instanceof String) return (String) v;
        // 整型（尤其 series_id 这类 19 位长整型）必须直接 toString，严禁经 double：
        // 超过 2^53 的 long 转 double 会丢失末几位精度（实例：7683457453203147801
        // → 7683457453203147776）。此前建议接口返回的数字型 series_id 全被改坏，
        // 与网页搜索页的字符串型 series_id_str 去重时互不相等 → 同一部剧出现
        // 两张卡片，坏 ID 那张点进去必然 404（用户看到的「重复的第十/九季，
        // 一个连不上一个能看」即此因）。
        if (v instanceof Long || v instanceof Integer) return String.valueOf(v);
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (d == Math.floor(d) && !Double.isInfinite(d)) {
                return String.valueOf((long) d);
            }
            return String.valueOf(d);
        }
        return String.valueOf(v);
    }

    private static int parseDoubleInt(Object v) {
        try {
            return (int) Double.parseDouble(valueToString(v).trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && !v.isEmpty()) return v;
        }
        return "";
    }

    private static String encode(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8")
                    .replace("+", "%20")
                    .replace("*", "%2A");
        } catch (Exception e) {
            return s;
        }
    }
}
