package com.houg.tv.net;

import android.content.Context;
import android.content.SharedPreferences;

import com.houg.tv.util.AppLog;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.Locale;

/**
 * HEVC 解码否决的<b>持久化</b>标记。
 *
 * <p>背景（BUG：32 位 / 低内存机型反复被 HEVC 卡死）：{@link NetClient} 原来的
 * {@code disableHevc()} 只改进程内静态变量，进程一重启、系统一杀后台就恢复默认，
 * 于是同一台设备每次冷启动都会重新选中 HEVC，再死一次——线上小米平板 1
 * （mocha / Tegra K1、1928MB RAM、armeabi-v7a）的 HEVC 只是 partial 加速，
 * 首帧失败甚至 native abort（进程被解码器直接拖死，走不到任何 Java 回调）。
 *
 * <p>本类把「这台设备解不动 HEVC」这件事写进 SharedPreferences：
 * <ul>
 *   <li>同一设备累计 {@link #HEVC_VETO_FAIL_THRESHOLD} 次 HEVC 解码类失败后落盘；</li>
 *   <li>落盘后 {@link #shouldAvoidHevc(Context)} 为 true，取流默认只要 H.264 变体；</li>
 *   <li>{@link #HEVC_VETO_TTL_MS} 到期自动失效（系统升级/换 ROM 后重新给 HEVC 机会）；</li>
 *   <li>用户手动切回硬解时 {@link #clear(Context)} 立即清除；</li>
 *   <li>native abort 在进程内没机会记账，所以 {@link #attach(Context)} 会读上一次
 *       启动的日志尾部，识别「上个会话是解码器崩掉的」并按一次失败计入。</li>
 * </ul>
 *
 * <p>总开关 {@link #HEVC_VETO_PERSIST_ENABLED} 关掉即完全旁路（回滚用），
 * 此时 shouldAvoidHevc 恒 false、noteFailure 不写盘、attach 不扫日志。
 */
public final class HevcVeto {

    /**
     * 持久化否决总开关。<b>回滚用</b>：改为 false 后所有行为退回「只内存否决」，
     * 不读不写 SharedPreferences、不扫启动日志。
     */
    public static final boolean HEVC_VETO_PERSIST_ENABLED = true;

    /** 累计多少次 HEVC 解码类失败后落盘否决（同一设备/同一安装内计数）。 */
    public static final int HEVC_VETO_FAIL_THRESHOLD = 2;

    /** 否决有效期：7 天。到期自动清除，重新给 HEVC 一次机会。 */
    public static final long HEVC_VETO_TTL_MS = 7L * 24L * 60L * 60L * 1000L;

    /**
     * native abort（进程被解码器硬崩杀掉）单次即落盘。
     *
     * <p>这类故障重试代价最高（不是黑屏而是整个播放进程消失），且日志里能拿到
     * 明确证据（崩溃会话最后几行就是解码失败/画面停滞），不值得再等第二次。
     */
    public static final boolean HEVC_VETO_NATIVE_ABORT_IMMEDIATE = true;

    /** 「上个会话是解码器崩的」判定窗口：解码失败后只剩这么多行日志即视为崩溃。 */
    public static final int HEVC_VETO_ABORT_TAIL_LINES = 12;

    /** apply 日志限流：取流路径会高频查询，1 分钟内只打一条，避免刷爆日志。 */
    public static final long HEVC_VETO_APPLY_LOG_GAP_MS = 60_000L;

    /** 启动时读日志尾部的字节上限（两代日志合计最多 ~200k 字符，512KB 足够）。 */
    private static final long HEVC_VETO_LOG_TAIL_BYTES = 512L * 1024L;

    private static final String TAG = "HevcVeto";

    /** 独立 prefs，便于手动清除与线上取证（不混进 player_prefs）。 */
    private static final String PREFS = "hg_hevc_veto";

    /** 已累计的 HEVC 解码失败次数。 */
    private static final String KEY_FAILS = "hevc_veto_fails";
    /** 否决到期时间（epoch ms）；0 或已过期＝未否决。 */
    private static final String KEY_UNTIL = "hevc_veto_until";
    /** 触发否决的原因（日志/报告用，便于线上判断是哪类失败）。 */
    private static final String KEY_REASON = "hevc_veto_reason";

    /** 解码类失败的日志痕迹（PlayerActivity 三级自救与停滞自救都会打）。 */
    private static final String[] DECODER_FAIL_MARKERS = {
            "ERROR_CODE_DECODER_INIT_FAILED",
            "ERROR_CODE_DECODING_FAILED",
            "ERROR_CODE_DECODER_QUERY_FAILED",
            "解码失败(",
            "画面停滞",
            "运行期否决 HEVC",
    };

    /** 本类自己打的记账/清除标记：出现在失败之后说明已经记过账，不再重复计。 */
    private static final String MARK_NOTE = "HgHevcVeto action=note";
    private static final String MARK_CLEAR = "HgHevcVeto action=clear";

    /** AppLog 每次 attach 写的启动分隔行，用于切出「上一个会话」。 */
    private static final String MARK_SESSION = "\n===== 启动 ";

    private static final Object LOCK = new Object();

    private static Context appCtx;
    private static long lastApplyLogAt = 0L;

    private HevcVeto() {
    }

    /**
     * 在 Application.onCreate 里调用（必须在 {@code AppLog.attach()} 之后，
     * 日志文件才存在）。会扫一次上一次启动的日志尾部，识别 native abort。
     */
    public static void attach(Context context) {
        Context ctx = resolve(context);
        if (ctx != null) appCtx = ctx;
        if (!HEVC_VETO_PERSIST_ENABLED) {
            AppLog.INSTANCE.d(TAG, "HgHevcVeto action=attach enabled=0 旁路（回滚开关）");
            return;
        }
        if (ctx == null) return;
        try {
            recoverFromPreviousSession(ctx);
        } catch (Throwable t) {
            AppLog.INSTANCE.e(TAG, "HgHevcVeto action=recover error", t);
        }
        SharedPreferences sp = prefs(ctx);
        boolean avoid = shouldAvoidHevc(ctx);
        AppLog.INSTANCE.d(TAG, "HgHevcVeto action=attach fails=" + sp.getInt(KEY_FAILS, 0)
                + " avoid=" + (avoid ? 1 : 0)
                + " ttl=" + formatTtl(remainingTtl(sp))
                + " reason=" + sp.getString(KEY_REASON, ""));
    }

    /**
     * 当前设备是否应避开 HEVC（落盘否决生效中）。
     *
     * <p>取流路径（{@link NetClient#videoModel} 等）会高频调用，实现必须是纯内存 +
     * SharedPreferences 内存缓存；日志做了限流。
     */
    public static boolean shouldAvoidHevc(Context context) {
        if (!HEVC_VETO_PERSIST_ENABLED) return false;
        Context ctx = resolve(context);
        if (ctx == null) return false;
        synchronized (LOCK) {
            SharedPreferences sp = prefs(ctx);
            long now = System.currentTimeMillis();
            long until = sp.getLong(KEY_UNTIL, 0L);
            if (until <= 0L) return false;
            if (until <= now) {
                int fails = sp.getInt(KEY_FAILS, 0);
                sp.edit().remove(KEY_UNTIL).remove(KEY_REASON)
                        .putInt(KEY_FAILS, 0).commit();
                AppLog.INSTANCE.d(TAG, "HgHevcVeto action=expire fails=" + fails + " ttl=0");
                return false;
            }
            if (now - lastApplyLogAt >= HEVC_VETO_APPLY_LOG_GAP_MS) {
                lastApplyLogAt = now;
                AppLog.INSTANCE.d(TAG, "HgHevcVeto action=apply fails=" + sp.getInt(KEY_FAILS, 0)
                        + " ttl=" + formatTtl(until - now)
                        + " reason=" + sp.getString(KEY_REASON, ""));
            }
            return true;
        }
    }

    /**
     * 记一次 HEVC 解码失败；达到阈值（或 native abort）时同步落盘否决。
     *
     * @param context 任意 Context；传 null 用 {@link #attach(Context)} 时的 Application
     * @param reason  失败原因，写进日志与 prefs（如 {@code decode_retry2:ERROR_CODE_DECODER_INIT_FAILED}）
     * @return 本次之后是否处于「应避开 HEVC」状态
     */
    public static boolean noteFailure(Context context, String reason) {
        if (!HEVC_VETO_PERSIST_ENABLED) return false;
        Context ctx = resolve(context);
        if (ctx == null) return false;
        String why = reason == null || reason.trim().isEmpty() ? "unknown" : reason.trim();
        boolean hard = HEVC_VETO_NATIVE_ABORT_IMMEDIATE && why.startsWith("native_abort");
        synchronized (LOCK) {
            SharedPreferences sp = prefs(ctx);
            long now = System.currentTimeMillis();
            long until = sp.getLong(KEY_UNTIL, 0L);
            int fails = sp.getInt(KEY_FAILS, 0);
            if (until > now && !hard) {
                // 已经在否决期内：不重复累加，避免「一次崩溃记十次」把 TTL 越拖越长。
                AppLog.INSTANCE.d(TAG, "HgHevcVeto action=note skip=vetoed fails=" + fails
                        + " ttl=" + formatTtl(until - now) + " reason=" + why);
                return true;
            }
            fails++;
            boolean lock = hard || fails >= HEVC_VETO_FAIL_THRESHOLD;
            if (lock) until = now + HEVC_VETO_TTL_MS;
            SharedPreferences.Editor ed = sp.edit()
                    .putInt(KEY_FAILS, fails)
                    .putString(KEY_REASON, why);
            if (lock) ed.putLong(KEY_UNTIL, until);
            // 同步 commit：这一笔可能正好发生在 native abort 之前，apply() 的异步写
            // 在进程被信号杀掉时并不保证落盘，等于白记。
            boolean persisted = ed.commit();
            AppLog.INSTANCE.d(TAG, "HgHevcVeto action=note fails=" + fails
                    + " threshold=" + HEVC_VETO_FAIL_THRESHOLD
                    + " ttl=" + formatTtl(lock ? HEVC_VETO_TTL_MS : 0L)
                    + " lock=" + (lock ? 1 : 0)
                    + " hard=" + (hard ? 1 : 0)
                    + " persisted=" + (persisted ? 1 : 0)
                    + " reason=" + why);
            return lock;
        }
    }

    /**
     * 手动清除落盘否决（用户在播放器里显式切回硬解时调用）。
     *
     * <p>即使 {@link #HEVC_VETO_PERSIST_ENABLED} 已关掉也照常清除，方便回滚后收拾残留标记。
     *
     * @return 清除前是否有生效中的否决
     */
    public static boolean clear(Context context) {
        Context ctx = resolve(context);
        if (ctx == null) return false;
        synchronized (LOCK) {
            SharedPreferences sp = prefs(ctx);
            long now = System.currentTimeMillis();
            long until = sp.getLong(KEY_UNTIL, 0L);
            int fails = sp.getInt(KEY_FAILS, 0);
            boolean active = until > now;
            sp.edit().remove(KEY_UNTIL).remove(KEY_REASON)
                    .putInt(KEY_FAILS, 0).commit();
            lastApplyLogAt = 0L;
            AppLog.INSTANCE.d(TAG, "HgHevcVeto action=clear fails=" + fails
                    + " ttl=" + formatTtl(until > 0L ? Math.max(0L, until - now) : 0L)
                    + " was_active=" + (active ? 1 : 0));
            return active;
        }
    }

    /**
     * 从上一次启动的日志尾部识别「解码器把进程拖死了」。
     *
     * <p>判定链（全部满足才算命中，宁可漏报不误伤 H.264）：
     * <ol>
     *   <li>日志里存在解码类失败痕迹（解码失败/画面停滞/初始化失败）；</li>
     *   <li>该痕迹之后没有本类的 action=note / action=clear（说明当时没来得及记账，
     *       或已经记过账——后者 prefs 里已有计数，不重复）；</li>
     *   <li>痕迹之后只剩不超过 {@link #HEVC_VETO_ABORT_TAIL_LINES} 行日志
     *       （正常退出/继续播放会打很多行，进程被 native abort 杀掉则直接断在这里）；</li>
     *   <li>失败时正在播的是 HEVC 片源（日志里最近一条「选中 codec=」是 HEVC）。</li>
     * </ol>
     * 命中后按 native abort 记一次失败，{@link #HEVC_VETO_NATIVE_ABORT_IMMEDIATE}
     * 打开时立即落盘否决。
     */
    private static void recoverFromPreviousSession(Context ctx) throws Exception {
        File dir = new File(ctx.getFilesDir(), "logs");
        String prev = segmentBeforeLastStart(readTail(new File(dir, "applog.txt")));
        if (prev.trim().isEmpty()) {
            // 上个会话结束前正好触发日志轮转：内容整段进了 applog-old.txt
            prev = segmentBeforeLastStart(readTail(new File(dir, "applog-old.txt")));
        }
        if (prev.trim().isEmpty()) {
            AppLog.INSTANCE.d(TAG, "HgHevcVeto action=recover prev=none");
            return;
        }
        int dec = lastIndexOfAny(prev, DECODER_FAIL_MARKERS);
        if (dec < 0) {
            AppLog.INSTANCE.d(TAG, "HgHevcVeto action=recover prev=clean");
            return;
        }
        int note = prev.lastIndexOf(MARK_NOTE);
        int clear = prev.lastIndexOf(MARK_CLEAR);
        if (note > dec || clear > dec) {
            AppLog.INSTANCE.d(TAG, "HgHevcVeto action=recover prev=decoder_fail accounted=1");
            return;
        }
        int linesAfter = countLinesAfter(prev, dec);
        if (linesAfter > HEVC_VETO_ABORT_TAIL_LINES) {
            AppLog.INSTANCE.d(TAG, "HgHevcVeto action=recover prev=decoder_fail"
                    + " clean_exit_after=" + linesAfter);
            return;
        }
        String codec = codecSelectedNear(prev, dec);
        if (!isHevcName(codec)) {
            AppLog.INSTANCE.d(TAG, "HgHevcVeto action=recover prev=decoder_fail codec="
                    + (codec.isEmpty() ? "?" : codec) + " skip=non_hevc");
            return;
        }
        AppLog.INSTANCE.d(TAG, "HgHevcVeto action=recover prev=decoder_abort codec="
                + codec + " lines_after=" + linesAfter + " hard=1");
        noteFailure(ctx, "native_abort:prev_session");
    }

    // ==================== 日志解析工具（java.io 即可，兼容 API 21） ====================

    /** 读文件尾部至多 maxBytes 字节（UTF-8），丢掉可能是半行/半个汉字的开头。 */
    private static String readTail(File f) throws Exception {
        if (f == null || !f.exists() || !f.isFile()) return "";
        long len = f.length();
        if (len <= 0L) return "";
        long from = Math.max(0L, len - HEVC_VETO_LOG_TAIL_BYTES);
        RandomAccessFile raf = new RandomAccessFile(f, "r");
        try {
            raf.seek(from);
            byte[] buf = new byte[(int) Math.min(len - from, HEVC_VETO_LOG_TAIL_BYTES)];
            int read = 0;
            while (read < buf.length) {
                int n = raf.read(buf, read, buf.length - read);
                if (n <= 0) break;
                read += n;
            }
            String s = new String(buf, 0, read, "UTF-8");
            if (from > 0L) {
                int nl = s.indexOf('\n');
                if (nl >= 0) s = s.substring(nl + 1);
            }
            return s;
        } finally {
            raf.close();
        }
    }

    /** 切出「最后一个启动标记之前」的内容，也就是上一个进程会话的日志。 */
    private static String segmentBeforeLastStart(String log) {
        if (log == null || log.isEmpty()) return "";
        int idx = log.lastIndexOf(MARK_SESSION);
        if (idx < 0) return "";
        return log.substring(0, idx);
    }

    private static int lastIndexOfAny(String text, String[] markers) {
        int best = -1;
        for (String m : markers) {
            int i = text.lastIndexOf(m);
            if (i > best) best = i;
        }
        return best;
    }

    private static int countLinesAfter(String text, int idx) {
        int n = 0;
        for (int i = idx; i < text.length(); i++) {
            if (text.charAt(i) == '\n') n++;
        }
        return n;
    }

    /** 失败位置附近最近一次选中的编码（NetClient 的「选中 codec=」日志）。 */
    private static String codecSelectedNear(String prev, int markerIdx) {
        String c = lastCodecIn(prev.substring(Math.max(0, markerIdx - 8000), markerIdx));
        if (c.isEmpty()) c = lastCodecIn(prev.substring(0, markerIdx));
        return c;
    }

    private static String lastCodecIn(String text) {
        int idx = text.lastIndexOf("选中 codec=");
        if (idx < 0) return "";
        int start = idx + "选中 codec=".length();
        int end = start;
        while (end < text.length()) {
            char ch = text.charAt(end);
            if (ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t' || ch == ',') break;
            end++;
        }
        return text.substring(start, end).trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isHevcName(String codec) {
        if (codec == null) return false;
        String c = codec.toLowerCase(Locale.ROOT);
        return c.contains("bytevc1") || c.contains("h265") || c.contains("hevc")
                || c.contains("hvc1");
    }

    // ==================== prefs / 格式化 ====================

    private static Context resolve(Context context) {
        if (context != null) {
            Context c = context.getApplicationContext();
            return c != null ? c : context;
        }
        return appCtx;
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static long remainingTtl(SharedPreferences sp) {
        long until = sp.getLong(KEY_UNTIL, 0L);
        long left = until - System.currentTimeMillis();
        return left > 0L ? left : 0L;
    }

    /** 日志/报告用的 TTL 格式：{@code 6d23h}、{@code 59m}、{@code 0}。 */
    private static String formatTtl(long ms) {
        if (ms <= 0L) return "0";
        long minutes = ms / 60_000L;
        if (minutes < 60L) return minutes + "m";
        long hours = minutes / 60L;
        if (hours < 24L) return hours + "h" + (minutes % 60L) + "m";
        return (hours / 24L) + "d" + (hours % 24L) + "h";
    }
}
