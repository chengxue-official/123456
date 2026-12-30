package com.houg.tv.sign.metasec;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

import dalvik.system.InMemoryDexClassLoader;

/**
 * 官方 libmetasec_ml.so 移植签名器（仅 D:\hongguo\HougTime-apitest 隔离验证用）。
 *
 * 资源：app/src/main/jniLibs/arm64-v8a/libmetasec_ml.so（官方原样提取）
 *      app/src/main/assets/metasec/metasec_ms.bin（ms/bd/** + com.bytedance.mobsec 199 类合并 dex）
 *
 * 全部反射调用（本工程不引入官方类做编译期依赖），调用链照抄官方：
 *  加载：InMemoryDexClassLoader -> System.loadLibrary("metasec_ml")
 *  init：k3.a(16777219, 0, 0, null, appCtx)                 // 官方 i3.b
 *        MSConfig$Builder("8662", license).setClientType(0).build()
 *        MSManagerUtils.init(ctx, cfg) -> k3.a(67108865..)   // 官方 i3.c
 *        取 handle：k3.a(67108866, 0, 0, null, null)
 *  签名：k3.a(100663297, 0, handle, null, String[]{"metasec", url})   // https 分支
 *        备用 k3.a(0x20002, 0, tsSec, "http_sign_gen_all", String[]{url})
 *
 * 任何一步失败都打全栈（tag MetasecPort），返回 null 让上层回退自研签名。
 */
public final class MetasecSigner {

    private static final String TAG = "MetasecPort";
    private static final String DEX_ASSET = "metasec/metasec_ms.bin";

    /** 官方 AppProperty.getAppIdString() = String.valueOf(0x21d6)（e3.smali） */
    public static final String OFFICIAL_APP_ID = "8662";

    /** 官方 e3.smali 硬编码 license（7.4.7.32）。 */
    private static final String LICENSE =
            "10CS/42gNkYsyh4LRwuHcdVaVjG2i5BUsDfHUqCVBaxa/Bx60+MQutso9T7Ps/7BndgAAaVpcAAujIDjnIJHII740GgosokBd09F6HCAKmqaazJTJ2rc04TNl663tZDc6cEiCsesc73XvCq/XcM0s5BbW8VhXBjzutaaL+a9WT3a5mtor2CRVX3DT5KKaSSVqNXsH9JW+LnbyzIZeLlzHvvhhigsIgRC0K4ANnZAR49HZswPeF73VDxugL2v8aWxtx2jAA0wuFsx6fN5oMDk5aG0RMVzgu0RIyoMGQaF3LK7ezON";

    private static volatile boolean initialized = false;
    private static volatile long handle = 0L;
    private static volatile String initError = null;
    private static volatile String sdkVersion = "?";
    private static volatile String stageLog = "";

    private static volatile Method k3a;
    private static volatile Class<?> k3Class;
    private static volatile ClassLoader dexLoader;
    /** AP 列表采集完成的就绪标志（native 回调 onApListResult 时置位）。 */
    private static volatile boolean apListReady = false;
    private static volatile long apListReadyElapsed = -1L;
    /** init 起点，用于算"冷启动到就绪"的耗时。 */
    private static volatile long initAnchorMs = 0L;
    /** 交给 SwitchManager 的两个设置回调（官方 g3.a() 里就是这么接的）。 */
    private static volatile Object appSetFetcher;
    private static volatile Object appSetChecker;
    /** 就绪之前发生过多少次签名尝试（线上评估"被时序坑到"的比例）。 */
    private static final java.util.concurrent.atomic.AtomicInteger signBeforeReady =
            new java.util.concurrent.atomic.AtomicInteger();
    /** 单次 init 最多落多少行 HgSigner 打点（约 20 行，防刷屏撑爆日志文件）。 */
    private static final int MAX_INIT_HLOG = 20;
    private static final java.util.concurrent.atomic.AtomicInteger initHlogLines =
            new java.util.concurrent.atomic.AtomicInteger();
    /** 签名流水号：崩溃哨兵里的 id，和日志里的 attempt 对得上「断在第几次」。 */
    private static final java.util.concurrent.atomic.AtomicInteger signSeq =
            new java.util.concurrent.atomic.AtomicInteger();

    /** Official package version for PackageManager / ms.bd.c.q identity spoofing. */
    public static volatile int officialVersionCode = com.houg.tv.sign.PlaybackSigner.versionCodeInt();
    public static volatile String officialVersionName = com.houg.tv.sign.PlaybackSigner.msVersionName();
    /** Fallback Medusa tag10 fix switch (used only if MedusaFixer class is present). */
    public static volatile boolean MEDUSA_FIX_ENABLED = true;
    public static final String OFFICIAL_CERT_BASE64 = "MIIDQzCCAiugAwIBAgIEBw0StTANBgkqhkiG9w0BAQsFADBRMQswCQYDVQQGEwI4NjELMAkGA1UECBMCZ2QxCzAJBgNVBAcTAnN6MQswCQYDVQQKEwJmcTELMAkGA1UECxMCZnExDjAMBgNVBAMTBW5vdmVsMCAXDTIyMDYxNTA1Mjc0OVoYDzIxNDcwNTE2MDUyNzQ5WjBRMQswCQYDVQQGEwI4NjELMAkGA1UECBMCZ2QxCzAJBgNVBAcTAnN6MQswCQYDVQQKEwJmcTELMAkGA1UECxMCZnExDjAMBgNVBAMTBW5vdmVsMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAuB1/uxDh/YLg6a0ebBuelHUpv29c0hOxTx26uEqpx3zVdp4qb3i0V4UPOQhrZEwxW/HYv+03fJik7al019Y9jbtjefpHPdichIYfGz/AUUINkzYgP/3zok0wLpLxantgslv/skYhq/QPH86ZoGKagIlzWU3wtyiTyFaZOdU/9Xt9AEgeglR5YXp1ofsQnMoQxnar2ri/++VXJQACjxobryWKz2zYmQnqgR4klQXc0tlz7KkkOmX18GAMhIXVHzySB31o4nm+QGo3sZv7np52ACcEZg6zjT0hx9cfBxwHm+YNB9npzPcnE+w/YwRDFefRwOWFGE8RIB+9lth9fB58nQIDAQABoyEwHzAdBgNVHQ4EFgQUUz9p4bQzfOciFlgs6PYFMu1UU3swDQYJKoZIhvcNAQELBQADggEBAIwwnLAY2vZI8udQ98Si4YrDUAYV6QoarYU/BynSEm1Mg/0zlyHDlsDz6Esdojn28RmMlruNSxAfFd0GyMQ78LicIl8l9wN+iNxmOAK9YodJRYQHLc6KXntrCFJsfzLdbUg27JXKEui+rC69tuwXuyJmXDVwq3zD0yY0kdbZVV9X4R9IiIgD/kAp7I6hnqDEPWRxlI/WgiIA2vhvJbRNrES4vmrh9cXnSfM1WTRB1gwOdS3HQqInYZrdQMuHMj+55Yhfkggjvik6QbqYMOKE/gqtt/DFzZYdLNHYcIDLYhItGU/qfoCx7vKHUsI64/FNx/dBgyeWKMu2ln4NgsOis0k=";
    private static volatile Context appContextRef;

    /**
     * 崩溃哨兵：线上 32 位机型（MI PAD / q201）在「取流 → metasec 签名」这段里进程直接消失，
     * 没有 Java 栈、没有 crash.txt —— 说明死在 native 段，Java 侧 try/catch 抓不到。
     * 唯一可行的自救：进 native 之前落一个待办标记（同步 commit），正常返回后清掉；
     * 下次启动若发现标记还在，就证明上个进程确实死在这段 native 里，本机永久停用 metasec，
     * 让取流退回自研签名链（宁可空体/播放失败，也不要一点就闪退）。
     */
    private static final String PREF_GUARD = "hg_metasec_guard";
    private static final String K_PENDING = "risky_pending";
    private static final String K_DISABLED = "sign_disabled";
    /**
     * 停用哨兵的版本戳：记录「停用当时」的 app versionCode。
     * 只有 记录 vc >= 当前 vc 才算停用；升级后自动复位（线上 2.1.6.4 的坑：
     * 32 位机 :signer 子进程 native SIGSEGV 两次 → 落盘停用 → 之后所有版本都走
     * builtin 链(Medusa 652B) → 网关 200 空体，且没有任何路径能复位）。
     */
    private static final String K_DISABLED_VC = "sign_disabled_vc";
    /** 主进程 native 签名段「消失」累计次数（跨启动），第 2 次才落盘停用。 */
    private static final String K_CRASH_COUNT = "sign_crash_count";
    /** 上次运行过的 versionCode：启动时比对，发现升级就清哨兵。 */
    private static final String K_LAST_VC = "last_run_vc";
    private static volatile Boolean signDisabledCache = null;

    // ------------------------------------------------------------ G4/G7/G8 加固开关（可回滚）
    /**
     * G4 开关：死亡计数只认「原生崩溃证据」。
     *
     * <p>现象（2.1.6.3(219) 起）：bind-fail / binder-dead / 纯超时三者同罪，累计 2 次
     * 就 {@link #disableOnThisDevice} → 落盘 sign_disabled=true → 之后所有请求走 builtin
     * 链（只有 5 对签名头）→ 网关静默返回 200 空体。而全新安装、覆盖安装、ROM 拦一次
     * bindService 都会出现 bind-fail，那两次一次 native 都没碰。
     *
     * <p>决策：只有拿到原生崩溃证据才累加死亡数：① 子进程进 native 前 fsync 落盘的
     * 标记文件残留（进程死在 native 段里）；② API 30+ 的 ApplicationExitInfo
     * REASON_CRASH_NATIVE；③ 退出描述/回溯里出现 SIGSEGV、SIGABRT、signal 11、signal 6
     * 这类致命信号关键字。其余（bind-fail / 纯超时 / 无证据的 binder-dead）只做
     * 「本会话否决」，进程重启自动恢复。置 false 回到 2.1.6.3 行为（来者皆计数）。
     */
    public static final boolean SIGN_DEATH_NATIVE_ONLY = true;

    /**
     * G7 开关与限时：:signer 的 init 段整体限时。
     *
     * <p>2.1.7.2 修正：旧值 2500ms 把慢机冷启动（dex 加载 + native init 常需 4~8s）一律
     * 判成 init-timeout，并置旧的 initTimedOut / sessionVeto 标志永久锁死到进程重启
     * （vivo Y66i A 13:00 整段取流 0ms 返回 signed=false 的元凶）。现在放宽到 10s，
     * 且超时只是**有期限的退避**（{@link #INIT_RETRY_COOLDOWN_MS} 后可再试一次，
     * 守护线程仍在跑时由 initInFlight 自然等待，绝不判死刑）。
     */
    public static final boolean SIGN_INIT_TIMEOUT_ENABLED = true;
    public static final long SIGN_INIT_TIMEOUT_MS = 10_000L;
    /** init 超时后的重试冷却（ms）：不是永不重试，冷却过后允许下一次 binder 调用再等一次。 */
    public static final long INIT_RETRY_COOLDOWN_MS = 8_000L;

    /**
     * G8 开关：主进程在进 native（binder 往返）前同步 commit 写 risky_pending。
     *
     * <p>现象：{@link #beginRisky} 在 ISO_MODE 下直接 return，而主进程 init 又被
     * SIGN_IN_SUBPROCESS_ONLY 闸门挡住，全仓没有第二个调用方 → risky_pending 永不写入，
     * {@link #recoverFromCrash} 只能处理 2.1.6.x 的历史残留，崩溃哨兵形同作废。
     *
     * <p>决策：由 {@code MetasecIso.call()} 在真正取流的 binder 往返前后成对写入/清除
     * （带 vid / 时间戳 / 版本戳），主进程死在 native 段里，下次启动 recoverFromCrash 才有据
     * 可依。置 false 回到「谁都不写」。
     */
    public static final boolean SIGN_RISKY_PENDING = true;

    /** 上次 init 超时的时间戳：冷却期内不重复排队 init，过了冷却期允许重试。 */
    private static volatile long lastInitTimeoutAt = 0L;
    /** 上次 init 失败（非超时）的时间戳与冷却，防 150ms 轮询把 handler 线程打满。 */
    private static volatile long lastInitFailAt = 0L;
    private static final long INIT_FAIL_COOLDOWN_MS = 5_000L;
    /** init 守护线程是否在跑：并发调用时只允许一个 init 进 native。 */
    private static final java.util.concurrent.atomic.AtomicBoolean initInFlight =
            new java.util.concurrent.atomic.AtomicBoolean();
    /**
     * 子进程进 native 前落盘的文件标记（不写 prefs：主/子进程同时读写同一个 SharedPreferences
     * 不安全；单文件覆写在 Linux 上是原子的）。进程被 native 段带走后残留 = 死在 native 里的证据。
     */
    private static final String F_NATIVE_PENDING = "metasec_native_pending";


    private MetasecSigner() {
    }

    private static android.content.SharedPreferences guardPref() {
        Context c = appContextRef;
        if (c == null) {
            try {
                c = com.houg.tv.App.INSTANCE.getInstance();
            } catch (Throwable ignore) {
            }
        }
        if (c == null) return null;
        try {
            return c.getSharedPreferences(PREF_GUARD, Context.MODE_PRIVATE);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 当前 app（本包，非 metasec 伪装的官方版）versionCode；取不到返回 0。 */
    public static int appVersionCode() {
        try {
            return com.houg.tv.BuildConfig.VERSION_CODE;
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * 本机是否已被判定「metasec 会杀进程」。为 true 时所有签名入口都必须绕开。
     *
     * <p>停用是**带版本戳**的：只有 落盘 vc >= 当前 vc 才算停用。当前版本号更高
     * （用户升级了）说明当初那条崩溃路径可能已被修掉，自动清哨兵并返回 false，
     * 否则 2.1.6.4 那种「一次崩 → 永久 builtin(652B) → 200 空体」永远治不好。
     */
    public static boolean signDisabled() {
        // 2.1.7.3：落盘停用已废弃（builtin 链 100% 200 空体，锁死 metasec = 看不了）。
        // 若历史 prefs 还留着旧版写入的 sign_disabled=true，直接视为 false 并顺手清盘。
        Boolean c = signDisabledCache;
        if (c != null) return c.booleanValue();
        boolean v = false;
        try {
            android.content.SharedPreferences sp = guardPref();
            v = sp != null && sp.getBoolean(K_DISABLED, false);
            if (v) {
                clearPersistedDisabled("legacy-prefs");
            }
        } catch (Throwable ignore) {
        }
        v = false;
        signDisabledCache = Boolean.valueOf(v);
        return v;
    }

    /** 进入会调 native 的高危段：先同步落盘待办标记，进程当场死也留得住。 */
    public static void beginRisky(String what) {
        beginRisky(what, "-");
    }

    /**
     * G8：主进程进 native（binder 往返）前的待办标记。
     *
     * <p>为什么不再短路 {@link #ISO_MODE}：原来那套「子进程不写 prefs，主进程 init 会自己
     * beginRisky」的假设，被 {@link #SIGN_IN_SUBPROCESS_ONLY} 打穿了 —— 主进程 init 被闸门
     * 挡住，全仓也没有第二个调用方，于是 risky_pending 永远没人写，recoverFromCrash 只能
     * 读到 2.1.6.x 的历史残留，崩溃哨兵实际上作废。
     *
     * <p>为什么必须 commit 不能 apply：主进程如果死在 native 段里，apply 的内存队列随进程
     * 一起消失，标记等于没写；commit 同步落到磁盘再返回。代价是一次 fsync，只在真正取流的
     * 往返前后各一次（aplist 轮询不做，避免每 800ms 一次 fsync）。
     *
     * <p>写失败不能影响正常流程：整段 try/catch 吞掉，最坏结果只是这一次崩溃没记账。
     *
     * @param vid 取流接口的 vid，纯诊断字段（现场只能拿到 applog，要在日志里看出是谁崩的）
     */
    public static void beginRisky(String what, String vid) {
        if (!SIGN_RISKY_PENDING) return;
        try {
            android.content.SharedPreferences sp = guardPref();
            if (sp == null) return;
            // 带版本戳与 pid：升级后残留的待办若确认来自旧包，recoverFromCrash 直接丢弃；
            // scenarios/pid 用于在日志里区分「主进程死」还是「子进程死」。
            String tag = what + "@" + System.currentTimeMillis()
                    + " vc=" + appVersionCode()
                    + " pid=" + android.os.Process.myPid()
                    + " vid=" + (vid == null || vid.isEmpty() ? "-" : vid);
            sp.edit().putString(K_PENDING, tag).commit();
            log("HgSignSentinel action=risky-begin " + tag);
        } catch (Throwable ignore) {
        }
    }

    /** 高危段正常走完：清标记。native 段崩掉时这一步不会执行，标记留到下次启动。 */
    public static void endRisky() {
        endRisky(true);
    }

    /**
     * 高危段结束。
     *
     * @param completed true  = native 段完整返回，说明这条路径本身是通的（上次死亡属偶发），
     *                  崩溃计数一并清零；
     *                  false = 主进程活着但 native 段没走通（子进程死/超时），只清待办标记，
     *                  不动崩溃计数 —— 否则每失败一次就把一次真实的原生死亡洗掉，
     *                  哨兵永远数不到 {@link #CRASH_LIMIT}。
     */
    public static void endRisky(boolean completed) {
        if (!SIGN_RISKY_PENDING) return;
        try {
            android.content.SharedPreferences sp = guardPref();
            if (sp == null) return;
            android.content.SharedPreferences.Editor e = sp.edit().remove(K_PENDING);
            if (completed) e.remove(K_CRASH_COUNT);
            e.commit();
        } catch (Throwable ignore) {
        }
    }

    // ------------------------------------------------------------ G4：原生死亡证据
    // 判据只有一个：「这个进程是死在 native 里的」。bind 失败、binder 断连、纯超时都不算 ——
    // 那些一次 native 都没碰，却能把整台机器永久打死（2.1.6.3 起 200 空体的主因）。

    /** 子进程进 native 前写的标记文件；主进程只读、子进程只写。 */
    private static java.io.File markerFile() {
        try {
            Context c = appContextRef;
            if (c == null) {
                try {
                    c = com.houg.tv.App.INSTANCE.getInstance();
                } catch (Throwable ignore) {
                }
            }
            if (c == null) return null;
            return new java.io.File(c.getFilesDir(), F_NATIVE_PENDING);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 子进程进 native 之前落一条「我现在在原生里」。
     *
     * <p>为什么用文件不用 prefs：主/子进程同时读写同一个 SharedPreferences 会互相覆盖
     * （MODE_MULTI_PROCESS 早废了）；单文件覆写是一次 write，进程被 native 段带走最多留下
     * 上一次的内容，不会读到半个旧值。
     *
     * <p>为什么 write 完就返回、不 fsync：native 段可能几毫秒后就 SIGSEGV，多一次 fsync
     * 就多几毫秒的暴露窗口；进程死后 page cache 仍会被内核写回，证据不会丢。
     */
    private static void markNativePending(String what) {
        if (!SIGN_DEATH_NATIVE_ONLY) return;
        try {
            java.io.File f = markerFile();
            if (f == null) return;
            java.io.FileOutputStream out = new java.io.FileOutputStream(f, false);
            try {
                String s = what + "@" + System.currentTimeMillis()
                        + " vc=" + appVersionCode() + " pid=" + android.os.Process.myPid();
                out.write(s.getBytes("UTF-8"));
                out.flush();
            } finally {
                out.close();
            }
        } catch (Throwable ignore) {
        }
    }

    /** native 段正常返回：删标记。崩在这里就删不掉，残留下次启动就是死亡证据。 */
    private static void clearNativePending() {
        try {
            java.io.File f = markerFile();
            if (f != null && f.exists()) f.delete();
        } catch (Throwable ignore) {
        }
    }

    /** 读走并删掉标记（只能消费一次，避免同一条证据被记两笔）。 */
    private static String consumeNativePending() {
        try {
            java.io.File f = markerFile();
            if (f == null || !f.exists()) return null;
            String s = null;
            try {
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                try {
                    long len = f.length();
                    byte[] buf = new byte[(int) Math.min(1024L, len + 1L)];
                    int n = in.read(buf);
                    if (n > 0) s = new String(buf, 0, n, "UTF-8");
                } finally {
                    in.close();
                }
            } finally {
                // 读没读到都删：坏文件留着只会每次启动都误报。
                f.delete();
            }
            return s;
        } catch (Throwable ignore) {
            return null;
        }
    }

    /**
     * G4：收集「原生崩溃证据」。返回 null = 没有证据，调用方只能做本会话否决。
     *
     * <p>三级证据源，按可信度降序：
     * <ol>
     * <li>API 30+ 的 ApplicationExitInfo（能区分「崩」和「被杀」，最权威）；</li>
     * <li>标记文件残留（进程死在 native 段里，那段代码中途没有机会删标记）；</li>
     * <li>退出描述/回溯里的致命信号关键字（SIGSEGV / SIGABRT / signal 11 / signal 6…）。</li>
     * </ol>
     *
     * @param sinceMs 本次 binder 往返开始的时间戳，只看这之后（+2s 容差）的退出记录，
     *                不拿历史上别的崩溃当这次死亡的证据。
     */
    public static String nativeCrashEvidence(long sinceMs) {
        try {
            Verdict v = exitVerdict(sinceMs);
            if (v.kind == Verdict.CRASH) {
                clearNativePending();
                return v.detail;
            }
            // 2.1.7.3：API<30 没有 ApplicationExitInfo，无法区分「SIGSEGV 崩溃」与
            // 「系统解绑 / LMK / 正常 stopService 把正在跑 native 的进程 SIGKILL」。
            // 2.1.7.2 把「native marker 残留」单独当崩溃证据，实测两台 API25/26 设备
            // 全部死于误报并永久停用。现在只认系统 exitInfo 的原生崩溃结论，
            // 其余一律当作普通进程退出（有界退避、不清标记永远不留雷）。
            clearNativePending();
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 退出记录判定结果：查不到 / 原生崩 / 有记录但不是原生崩。 */
    private static final class Verdict {
        static final int NONE = 0;
        static final int CRASH = 1;
        static final int OTHER = 2;
        final int kind;
        final String detail;

        Verdict(int kind, String detail) {
            this.kind = kind;
            this.detail = detail;
        }
    }

    private static Verdict exitVerdict(long sinceMs) {
        try {
            if (android.os.Build.VERSION.SDK_INT < 30) return new Verdict(Verdict.NONE, null);
            Context c = appContextRef;
            if (c == null) {
                try {
                    c = com.houg.tv.App.INSTANCE.getInstance();
                } catch (Throwable ignore) {
                }
            }
            if (c == null) return new Verdict(Verdict.NONE, null);
            android.app.ActivityManager am = (android.app.ActivityManager)
                    c.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return new Verdict(Verdict.NONE, null);
            java.util.List<android.app.ApplicationExitInfo> list =
                    am.getHistoricalProcessExitReasons(c.getPackageName(), 0, 16);
            if (list == null || list.isEmpty()) return new Verdict(Verdict.NONE, null);
            Verdict other = new Verdict(Verdict.NONE, null);
            for (int i = 0; i < list.size(); i++) {
                android.app.ApplicationExitInfo ei = list.get(i);
                if (ei == null) continue;
                String pn = null;
                try {
                    pn = ei.getProcessName();
                } catch (Throwable ignore) {
                }
                if (pn == null || !pn.endsWith(":signer")) continue;
                long ts = 0L;
                try {
                    ts = ei.getTimestamp();
                } catch (Throwable ignore) {
                }
                if (sinceMs > 0L && ts > 0L && ts + 2000L < sinceMs) continue;
                int reason = -1;
                try {
                    reason = ei.getReason();
                } catch (Throwable ignore) {
                }
                String desc = null;
                try {
                    desc = ei.getDescription();
                } catch (Throwable ignore) {
                }
                String trace = readExitTrace(ei);
                if (reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE) {
                    return new Verdict(Verdict.CRASH,
                            "exit=CRASH_NATIVE desc=" + shortStr(desc)
                                    + " trace=" + shortStr(trace));
                }
                String blob = (desc == null ? "" : desc) + " " + (trace == null ? "" : trace);
                if (looksLikeFatalSig(blob)) {
                    return new Verdict(Verdict.CRASH,
                            "exit=reason" + reason + " sig=" + shortStr(blob));
                }
                // 窗口内确有 :signer 的退出记录，但不是原生崩 → 结论明确，不再退回文件标记。
                other = new Verdict(Verdict.OTHER, "exit=reason" + reason + " desc=" + shortStr(desc));
            }
            return other;
        } catch (Throwable t) {
            return new Verdict(Verdict.NONE, null);
        }
    }

    /** 取退出记录的 trace（native 崩时带 signal 11 与回溯），只读前 8KB。 */
    private static String readExitTrace(android.app.ApplicationExitInfo ei) {
        try {
            java.io.InputStream in = ei.getTraceInputStream();
            if (in == null) return null;
            try {
                byte[] buf = new byte[8192];
                int n = in.read(buf);
                return n > 0 ? new String(buf, 0, n, "UTF-8") : null;
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            return null;
        }
    }

    /** 致命信号关键字：SIGSEGV/SIGABRT 以及 Android 回溯里的 "signal 11 (SIGSEGV)" 写法。 */
    private static boolean looksLikeFatalSig(String s) {
        if (s == null || s.length() == 0) return false;
        String l = s.toLowerCase(java.util.Locale.US);
        return l.contains("sigsegv") || l.contains("sigabrt") || l.contains("sigill")
                || l.contains("sigbus") || l.contains("sigfpe") || l.contains("sigtrap")
                || l.contains("signal 11") || l.contains("signal 6") || l.contains("signal 4")
                || l.contains("signal 7") || l.contains("signal 8") || l.contains("signal 5")
                || l.contains("fatal signal") || l.contains("native crash");
    }

    private static String shortStr(String s) {
        if (s == null || s.length() == 0) return "-";
        String t = s.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ');
        return t.length() <= 160 ? t : t.substring(0, 160) + "...";
    }

    /**
     * 独立签名进程（:signer）里为 true：此时不写崩溃哨兵 prefs。
     * SharedPreferences 跨进程不安全，记账统一由主进程 MetasecIso 依据 binder 死亡来判。
     */
    public static volatile boolean ISO_MODE = false;

    // ------------------------------------------------------------ 三条护栏开关（可回滚）
    // 线上 2.1.6.1(217)：MI PAD(q201)/Tegra K1 纯 32 位机型 21 次启动 21 次在取流前整进程
    // 消失，0 条 signer= / POST 日志（docs/qa/32bit/restart-at-playback.md）。死点只有一个：
    // 取流路径上 headless 的 native 签名段 SIGSEGV，Java 侧 try/catch 与
    // UncaughtExceptionHandler 都抓不到。所以护栏不能是「catch 一下」，只能是
    // 「把 native 关进别的进程 + 别在 32 位上推开新分支 + 崩过一次就别再拉」。

    /**
     * 主进程内禁止落 native：只有 :signer 子进程（SignerService）能执行 {@link #init}/
     * {@link #sign}，主进程一律走 binder。置 false 恢复 2.1.6.x 的「谁先调谁执行」。
     */
    public static final boolean SIGN_IN_SUBPROCESS_ONLY = true;

    /**
     * 6 头硬门槛按 ABI 降级：64 位维持 Argus/Gorgon/Helios/Khronos/Ladon/Medusa 六头全在；
     * 32 位放宽为「Medusa/Helios/Gorgon 三头非空即可发」，并且不再调用 2.1.2 从未用过的
     * k3.a(100663297)——纯 32 位 native 上正是这条分支 SIGSEGV（该机型只产 5 头，
     * 六头门槛必然把它推进去）。
     */
    public static final boolean PAIRS_GATE_ABI_AWARE = false;

    /** 死亡升级：:signer 累计死亡到 {@link #SIGN_DEATH_LIMIT} 后，本会话永久跳过原生。 */
    public static final boolean SIGN_DEATH_ESCALATE = true;

    /** 死亡升级阈值（次）。与 MetasecIso.MAX_DEATHS 同值时：2 次既落盘停用，也当轮熔断。 */
    public static final int SIGN_DEATH_LIMIT = 2;

    /** 单次 binder 签名的硬上限：超了就当子进程卡死在 native 里，绝不烧掉首播预算。 */
    public static final long SIGN_SUBPROCESS_TIMEOUT_MS = 12_000L;

    /**
     * 32 位是否允许调用 k3.a(100663297) —— 默认 false（永不调用）。
     *
     * <p>与 {@link #PAIRS_GATE_ABI_AWARE} 分开是故意的，两个独立语义：
     * <ul>
     *   <li>{@code PAIRS_GATE_ABI_AWARE=false} + 本开关 false = 32 位完全不碰 native
     *       （六头门槛原样，拿不到就回 null 走自研链，也不进死点分支）——这是 32 位机型
     *       最保守的配置；</li>
     *   <li>本开关 true = 恢复 2.1.6.x 的「32 位也敢调」，仅在确认 100663297 在 32 位上
     *       安全时打开（目前没有任何证据支持，只会复现 SIGSEGV）。</li>
     * </ul>
     */
    public static final boolean SIGN_ALLOW_32BIT_BRANCH_B = false;

    /**
     * 32 位在 {@code :signer} 子进程内允许尝试 branch B（k3.a(100663297)）—— **默认 false**。
     *
     * <p>为什么单开一个开关：branch B 在纯 32 位 native 上是 SIGSEGV 死点（
     * docs/qa/32bit/native-crash-surface.md G5，MI PAD 21/21 次启动全灭），但它也是 6 对
     * 签名头唯一可能来源（branch A 在 32 位只产 5 对）。「主进程内绝不试」与「子进程内敢试」
     * 必须能分开表达：本开关只在 {@link #inSignerProcess()} 成立时生效，主进程里恒为
     * false —— native 段把进程带走时，主进程里试等于拿播放器陪葬，子进程里试只是丢一次
     * 签名。{@link #SIGN_ALLOW_32BIT_BRANCH_B} 仍是总闸，两者做或运算：要整体关掉就把
     * 总闸与本开关一起置 false。
     *
     * <p><b>合入集成线时的裁决：本开关默认 false（实验态，未上真机）。</b>
     * 分支 04ec6f4 自带默认 true，是把实验直接推给全部 32 位设备的写法；集成线要的是
     * 「代码在、行为不变」——默认 false 时 {@link #allowBranchB()} 在 32 位恒返回 false，
     * 与合入前的 {@code !SIGN_ALLOW_32BIT_BRANCH_B && is32bitAbi()} 语义完全一致，
     * 6of6 硬门槛与自研链回落路径一行没动。要跑实验只改这一行常量重编。
     */
    public static final boolean SIGN_ALLOW_32BIT_BRANCH_B_IN_SUBPROCESS = false;

    /**
     * branch B（k3.a(100663297)）这次到底允不允许调用。
     *
     * <p>64 位：一直允许（原有行为不变）。32 位：{@code 总闸 || (子进程内试 && 本进程是
     * :signer)}，判定式即「is32bit && inSignerProcess()」，主进程内恒 false。
     */
    public static boolean allowBranchB() {
        if (!is32bitAbi()) return true;
        boolean total = SIGN_ALLOW_32BIT_BRANCH_B;
        boolean inSigner = SIGN_ALLOW_32BIT_BRANCH_B_IN_SUBPROCESS && inSignerProcess();
        boolean ok = total || inSigner;
        log("HgBranchB gate allow=" + (ok ? 1 : 0) + " bits=32"
                + " total=" + (total ? 1 : 0) + " inSignerProcess=" + (inSigner ? 1 : 0));
        return ok;
    }

    /** ABI 判定缓存：0=未判 1=纯 32 位 2=有 64 位能力。 */
    private static volatile int abi32Cache = 0;
    /** :signer 进程判定缓存：-1=未判 0=否 1=是。 */
    private static volatile int signerProcCache = -1;

    /**
     * 当前进程是不是 :signer 签名进程。
     *
     * <p>{@link #ISO_MODE} 由 SignerService.onCreate 置位，是权威信号；进程名判定用于兜住
     * 「子进程还没进 onCreate 就被调」和「有人把 service 挪回主进程」两种走样配置——
     * 后者一旦发生，native 就又回到主进程，护栏必须靠进程名自己认出来。
     */
    public static boolean inSignerProcess() {
        if (ISO_MODE) return true;
        int c = signerProcCache;
        if (c >= 0) return c == 1;
        boolean yes = false;
        String name = null;
        try {
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                name = android.app.Application.getProcessName();
            }
        } catch (Throwable ignore) {
        }
        if (name == null) {
            try {
                java.io.FileInputStream in = new java.io.FileInputStream("/proc/self/cmdline");
                byte[] buf = new byte[256];
                int n = in.read(buf);
                in.close();
                if (n > 0) name = new String(buf, 0, n).trim();
            } catch (Throwable ignore) {
            }
        }
        if (name != null) yes = name.endsWith(":signer");
        signerProcCache = yes ? 1 : 0;
        log("HgIso proc=" + name + " signerProcess=" + yes);
        return yes;
    }

    /**
     * 是否按 32 位规则走（无 arm64 能力，或本进程就是 32 位）。
     *
     * <p>判定源与 adb 上看到的一致：Build.SUPPORTED_ABIS 就是 ro.product.cpu.abilist，
     * Build.SUPPORTED_64_BIT_ABIS 为空 = 系统根本没有 64 位 ABI；有 64 位能力但我们的
     * armeabi-v7a 包在跑 = Process.is64Bit() 为 false，即「进程位数是 32」。
     */
    public static boolean is32bitAbi() {
        int c = abi32Cache;
        if (c != 0) return c == 1;
        boolean b32 = true;
        boolean proc64 = false;
        boolean dev64 = false;
        try {
            String[] a64 = android.os.Build.SUPPORTED_64_BIT_ABIS;
            dev64 = a64 != null && a64.length > 0;
            boolean canQueryProc = android.os.Build.VERSION.SDK_INT >= 23;
            if (canQueryProc) {
                try {
                    proc64 = android.os.Process.is64Bit();
                } catch (Throwable ignore) {
                }
            }
            // API 21/22 没有 Process.is64Bit()：退回「设备无 64 位 ABI」这个近似。
            b32 = !dev64 || (canQueryProc && !proc64);
        } catch (Throwable t) {
            log("HgAbi probe fail " + t);
        }
        abi32Cache = b32 ? 1 : 2;
        log("HgAbi mode=" + (b32 ? "32bit" : "64bit")
                + " abiList=" + java.util.Arrays.toString(android.os.Build.SUPPORTED_ABIS)
                + " dev64=" + dev64 + " proc64=" + proc64);
        return b32;
    }

    /**
     * 会话级否决改为**有期限退避**（毫秒时间戳，0=未否决）。
     * 旧逻辑一次 nativeVeto/sessionVeto 就把整个进程锁死在 builtin 直到重启，
     * 线上 0ms `signed=false alive=true` 全部由此造成。现在到期自动放行重试。
     */
    private static volatile long sessionVetoUntilMs = 0L;

    /** 当前是否处在会话级退避窗口内。 */
    public static boolean sessionVetoed() {
        long until = sessionVetoUntilMs;
        if (until == 0L) return false;
        if (System.currentTimeMillis() >= until) {
            clearSessionVeto("expired");
            return false;
        }
        return true;
    }

    /** 默认退避 60s（native 崩溃类）。 */
    public static void vetoThisSession(String why) {
        vetoThisSession(why, 60_000L);
    }

    /** 退避指定毫秒：窗口内不重试 native，到期自动恢复。 */
    public static void vetoThisSession(String why, long ms) {
        long until = System.currentTimeMillis() + Math.max(1000L, ms);
        sessionVetoUntilMs = until;
        log("HgSignSentinel action=session-veto reason=" + why + " backoffMs=" + Math.max(1000L, ms));
    }

    public static void clearSessionVeto(String why) {
        if (sessionVetoUntilMs == 0L) return;
        sessionVetoUntilMs = 0L;
        log("HgSignVeto clear reason=" + why);
    }

    /** 由主进程调用：本机判定 metasec 必崩，落盘停用（跨启动生效）。 */
    /**
     * 2026-12-30（2.1.7.3）：永不落盘停用 metasec。
     *
     * <p>2.1.7.1/2.1.7.2 线上实测：:signer 因 bind-only 解绑被 AMS 正常杀死时，
     * 进程恰好停在 k3.a(50331649) 内（native marker 未删），被误判成 SIGSEGV；
     * 累计 2 次即调本方法落盘 sign_disabled=true，此后所有取流走自研链（网关恒定
     * 200 len=0，via=节点 origin=200），机器被永久锁死到重装。子进程隔离的意义
     * 就是「子进程死了可以拉新的」——任何子进程死亡最多做有界退避，绝不永久停用。
     */
    public static void disableOnThisDevice(String why) {
        clearPersistedDisabled("disableOnThisDevice-downgraded:" + why);
        vetoThisSession("guard-temp:" + why, 30_000L);
        log("HgSignSentinel action=temp-veto ms=30000 reason=" + why);
        hlog("metasec never disabled on disk; backoff 30s instead of permanent disable");
    }

    /** 清掉落盘停用标记与本进程停用缓存，让被 2.1.7.x 误锁死的设备立刻恢复原生签名。 */
    public static void clearPersistedDisabled(String tag) {
        signDisabledCache = Boolean.FALSE;
        hardUnsupported = false;
        try {
            android.content.SharedPreferences sp = guardPref();
            if (sp != null) {
                sp.edit().remove(K_DISABLED).remove(K_DISABLED_VC).commit();
            }
        } catch (Throwable ignore) {
        }
        log("HgSignSentinel action=clear-disabled tag=" + tag);
    }

    /**
     * 启动时调用：上个进程若死在 native 签名段，按「第几次」决定处置。
     *
     * <p>第 1 次只做会话级规避（sessionVeto + 本进程 hardUnsupported），不动 prefs 里的
     * 停用标记——偶发崩溃不该让整台设备永久降级到 builtin 链（Medusa 652B → 200 空体）。
     * 第 2 次才落盘停用，且写入带当前 versionCode，升级后自动复位。
     */
    public static void recoverFromCrash(Context ctx) {
        try {
            if (ctx != null && appContextRef == null) appContextRef = ctx.getApplicationContext();
            android.content.SharedPreferences sp = guardPref();
            if (sp == null) return;
            String pending = sp.getString(K_PENDING, null);
            if (pending == null) return;
            // G8：标记里带版本戳。升级后首次启动若读到旧包留下的标记（vc 不一致），那是
            // 上一个包的死因，不拿它判新包的死刑 —— 直接丢弃（否则每次升级都可能一启动即停用）。
            int pendingVc = stampVc(pending);
            int nowVc = appVersionCode();
            if (pendingVc > 0 && nowVc > 0 && pendingVc != nowVc) {
                sp.edit().remove(K_PENDING).commit();
                hlog("recoverFromCrash drop=stale-vc pendingVc=" + pendingVc + " nowVc=" + nowVc);
                return;
            }
            int n = sp.getInt(K_CRASH_COUNT, 0) + 1;
            sp.edit().remove(K_PENDING).putInt(K_CRASH_COUNT, n).commit();
            log("HgSignSentinel action=crash-recover count=" + n + "/" + CRASH_LIMIT
                    + " pending=" + pending);
            hlog("recoverFromCrash count=" + n + "/" + CRASH_LIMIT + " pending=" + pending);
            if (n >= CRASH_LIMIT) {
                disableOnThisDevice("主进程 native 签名段连续 " + n + " 次消失（" + pending + "）");
            } else {
                // 有期限退避（15s），绝不把一次切后台被杀的残留 pending 放大成 5 分钟全空。
                vetoThisSession("native-crash#" + n + "/" + CRASH_LIMIT + " pending=" + pending, 15_000L);
            }
        } catch (Throwable ignore) {
        }
    }

    /** 从 "what@ts vc=123 pid=… vid=…" 里抠 versionCode；没有就返回 -1。 */
    private static int stampVc(String tag) {
        if (tag == null) return -1;
        int i = tag.indexOf(" vc=");
        if (i < 0) return -1;
        int s = i + 4;
        int e = s;
        while (e < tag.length() && Character.isDigit(tag.charAt(e))) e++;
        if (e <= s) return -1;
        try {
            return Integer.parseInt(tag.substring(s, e));
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * 启动时把哨兵状态压成一行打进 applog。
     *
     * <p>为什么必须有这一行：现场只拿得到用户上传的 applog（logcat 拿不到），排查
     * 「这台机器为什么不用 metasec」时要在一条里看到全部开关状态：是落盘停用
     * （disabled=1 且 disabledVc 有值）、还是本会话否决（veto=1，重启自动恢复）、
     * 还是原生崩溃计数已到阈值（crash=2/2）。之前这些信息散在十几行里、且大部分
     * 前缀不在 critical() 白名单，等于没有。
     */
    public static void logStartupState() {
        try {
            boolean disabled = signDisabled();
            android.content.SharedPreferences sp = guardPref();
            int crashCount = sp == null ? 0 : sp.getInt(K_CRASH_COUNT, 0);
            int disabledVc = sp == null ? 0 : sp.getInt(K_DISABLED_VC, 0);
            log("HgSignSentinel state disabled=" + (disabled ? 1 : 0)
                    + " disabledVc=" + disabledVc
                    + " nowVc=" + appVersionCode()
                    + " crash=" + crashCount + "/" + CRASH_LIMIT
                    + " veto=" + (sessionVetoed() ? 1 : 0)
                    + " initTimeout=" + (lastInitTimeoutAt > 0L ? 1 : 0)
                    + " deathMode=" + (SIGN_DEATH_NATIVE_ONLY ? "native-only" : "legacy")
                    + " initMs=" + (SIGN_INIT_TIMEOUT_ENABLED ? SIGN_INIT_TIMEOUT_MS : -1L)
                    + " risky=" + (SIGN_RISKY_PENDING ? 1 : 0));
        } catch (Throwable ignore) {
        }
    }

    /**
     * 显式复位哨兵：清停用标记、版本戳、待办标记、进程内缓存/否决。
     *
     * <p>调用场景：版本升级（见 {@link #onUpgradeCheck}）、人工排查、以及「想再给
     * metasec 一次机会」的运维入口。之前全仓库没有任何清除 K_DISABLED 的路径，
     * 一次落盘就等于这台设备永久 builtin（线上 2.1.6.4 的根因）。
     */
    public static void clearSentinel(String why) {
        signDisabledCache = Boolean.FALSE;
        hardUnsupported = false;
        sessionVetoUntilMs = 0L;
        try {
            android.content.SharedPreferences sp = guardPref();
            if (sp != null) {
                sp.edit().remove(K_DISABLED)
                        .remove(K_DISABLED_VC)
                        .remove(K_PENDING)
                        .remove(K_CRASH_COUNT)
                        .commit();
            }
        } catch (Throwable ignore) {
        }
        log("HgSignSentinel action=clear reason=" + why);
    }

    /**
     * 启动钩子：当前 versionCode 高于上次运行版本号 → 视为升级，清哨兵。
     *
     * <p>这一步是 2.1.6.4 存量用户的唯一自愈路径：他们 prefs 里已经落了
     * sign_disabled=true（甚至没有版本戳），不主动清就永远 supported=false。
     */
    public static void onUpgradeCheck(Context ctx) {
        try {
            if (ctx != null && appContextRef == null) appContextRef = ctx.getApplicationContext();
            android.content.SharedPreferences sp = guardPref();
            if (sp == null) return;
            int nowVc = appVersionCode();
            int lastVc = sp.getInt(K_LAST_VC, 0);
            if (nowVc > 0 && nowVc > lastVc) {
                clearSentinel("upgrade");
                log("HgSignSentinel action=upgrade oldVc=" + lastVc + " nowVc=" + nowVc);
            }
            // 2.1.7.3：每次冷启动清掉任何遗留的落盘停用（2.1.7.1/2 误锁死的机器）
            // 以及上次进程留下的 native marker（解绑死亡残留，不是本次崩溃）。
            if (sp.getBoolean(K_DISABLED, false)) {
                clearPersistedDisabled("startup-prefs");
            }
            clearNativePending();
            clearSessionVeto("startup-reset");
            if (nowVc > 0 && nowVc != lastVc) {
                sp.edit().putInt(K_LAST_VC, nowVc).commit();
            }
        } catch (Throwable ignore) {
        }
    }

    /** 主进程 native 签名段「消失」的次数上限：第 2 次才落盘停用。 */
    private static final int CRASH_LIMIT = 2;

    public static String initError() {
        String e = initError;
        return e == null ? "" : e;
    }

    public static String stageLog() {
        return stageLog;
    }

    public static String sdkVersion() {
        return sdkVersion;
    }

    /** B 组实验：0=false(默认) / 1=true；只有显式 1 才放行 AP list 采集（其它值一律当 0，F4） */
    public static volatile int COMPLIANCE_MODE = 0;

    /** F1 开关：是否允许 InMemoryDexClassLoader 回退（默认 false，防双 k3 崩） */
    public static final boolean ALLOW_INMEMORY_DEX = false;

    /**
     * 采集档位：取值域只有 5（隐私未确认）/290（青少年）/99999（正常超额采集）。
     * 官方 e3.java:83-118 构造时传 99999，运行期不再改；我方此前传 1 属越界值，
     * native 会把「需要联网/需要 AP 列表/需要设备信息」的字段整段裁掉，
     * Medusa 因此长期停在 851~861B（官方 920~971B）。见 _metasec/MSCONFIG_DIFF.md P0。
     */
    public static int collectMode() {
        return COMPLIANCE_MODE == 0 ? 5 : 99999;
    }

    public static boolean ready() {
        return initialized;
    }

    /**
     * 本进程是否**可能**用上 metasec。
     *
     * <p>32 位包（只有 armeabi-v7a）里既没有 libmetasec_ml.so 也没有注入的官方
     * classesN.dex，[init] 必抛异常、apListReady 永假。调用方若不做判断就
     * `awaitApListReady(25000)`，每次取流白等 25 秒——正好等于整个
     * `APP_CHANNEL_BUDGET_MS`，等于把预算全烧在等待上。
     *
     * <p>一旦确定不可用就永久缓存：重试没有意义（缺的是包内文件，不是时序）。
     */
    public static boolean supported() {
        // :signer 子进程真正跑通了 init 时，清掉此前残留的非结构性 hardUnsupported（如超时/崩溃退避）。
        if (hardUnsupported && initialized) hardUnsupported = false;
        return !hardUnsupported;
    }

    /** 缺 dex / 缺 so 这类「结构性缺失」，重试无用，置位后 [supported] 恒 false。 */
    private static volatile boolean hardUnsupported = false;

    /**
     * 当前绑定给 metasec 的身份。native 头（Gorgon/Medusa）会内嵌 device_id，
     * 必须与请求 URL 里的 device_id 完全一致，否则网关直接静默丢弃（200 空体）。
     * 2026-12-05 实测：official 身份 + metasec 头 → 72KB 出流；our 身份 + 同一套头 → 空体。
     */
    private static volatile String boundDid = null;
    private static volatile String boundIid = null;

    /**
     * 台架身份注入（仅 bench 用）：非 null 时 native 头绑定这两个值，
     * 用于在 40s 内验证「任意新注册 did」是否被放行，不必改 prefs 重装。
     */
    public static volatile String INJECT_DID = null;
    public static volatile String INJECT_IID = null;

    /** 官方 dex 里的 MSManagerUtils 类（init 成功后留存，供换身份时复用）。 */
    private static volatile Class<?> msUtilsClass;

    /**
     * 只换身份、不重跑整链初始化。
     *
     * <p>MSManagerUtils.init 在同进程二次调用会返回 false（13:56 实测 rebind 后
     * msinit=false 直接判失败），所以换 did 只能走官方 post-init setter 那条路。
     * native 侧 boundDid 随之更新，后续签出的安全头内嵌的就是新 did。
     */
    private static void applyIdentityToManager() {
        Class<?> utils = msUtilsClass;
        if (utils == null) {
            log("applyIdentity skip: MSManagerUtils 未就绪");
            return;
        }
        try {
            Object mgr = utils.getMethod("get", String.class).invoke(null, OFFICIAL_APP_ID);
            if (mgr == null || mgr instanceof Boolean) {
                log("applyIdentity skip: manager=" + mgr);
                return;
            }
            Class<?> mc = mgr.getClass();
            StringBuilder sok = new StringBuilder();
            String[][] sv = {
                    {"setDeviceID", boundDid},
                    {"setInstallID", boundIid},
                    {"setBDDeviceID", boundDid},
                    {"setMsSettingConfig", "fidhWm1xcXVha3ZaZnF3aSc/cXdwYCknYVp2bGJrczBaZnF3aSc/cXdwYCknYVprZHNsWmZxd2knP2NkaXZgeA=="}
            };
            for (String[] kv : sv) {
                try {
                    mc.getMethod(kv[0], String.class).invoke(mgr, kv[1]);
                    sok.append(kv[0]).append("=ok;");
                } catch (Throwable t) {
                    sok.append(kv[0]).append("=FAIL;");
                }
            }
            log("IDENTITY applied did=" + boundDid + " iid=" + boundIid + " " + sok);
        } catch (Throwable t) {
            log("applyIdentity FAIL " + Log.getStackTraceString(t));
        }
    }

    public static String boundDid() {
        return boundDid;
    }

    /** native 侧当前绑定的 install_id（与 URL 里的 iid 比对用）。 */
    public static String boundIid() {
        return boundIid;
    }

    private static String currentDid() {
        String inject = INJECT_DID;
        if (inject != null && !inject.trim().isEmpty()) return inject.trim();
        try {
            if (com.houg.tv.sign.DeviceRegister.registered()) {
                return com.houg.tv.sign.DeviceRegister.deviceId();
            }
        } catch (Throwable ignore) {
        }
        return "1756337272796826"; // 尚未注册时的占位（注册完成后 init 会 rebind）
    }

    private static String currentIid() {
        String inject = INJECT_IID;
        if (inject != null && !inject.trim().isEmpty()) return inject.trim();
        try {
            if (com.houg.tv.sign.DeviceRegister.registered()) {
                return com.houg.tv.sign.DeviceRegister.installId();
            }
        } catch (Throwable ignore) {
        }
        return "1756337273341594"; // 尚未注册时的占位（注册完成后 init 会 rebind）
    }

    /**
     * 逐步初始化，每步落日志。返回 true = 全链成功。
     *
     * <p>刻意不加 synchronized：本方法内部会 worker.join(SIGN_INIT_TIMEOUT_MS)，
     * 持类锁等待会把所有并发的 synchronized sign() 全堵在门外。互斥由 initInFlight CAS 保证。
     */
    public static boolean init(Context ctx) {
        // 本机已判定 metasec 会杀进程：连 init 都不再碰，直接走自研链。
        initHlogLines.set(0);
        hlogCapped("init begin pid=" + android.os.Process.myPid()
                + " bits=" + abiBits()
                + " iso=" + ISO_MODE + " pkg=" + safePkg(ctx));
        if (signDisabled()) {
            hardUnsupported = true;
            hlog("hardUnsupported=true reason=signDisabled(本机已永久停用 metasec)");
            hlog("init false reason=signDisabled");
            return false;
        }
        // 主进程不许碰 native：init 里 System.loadLibrary(JNI_OnLoad)+k3.a(16777219) 已经
        // 踩进 native，32 位机型在这条路上同样有崩面。这里只拒绝执行，**不**置
        // hardUnsupported —— supported() 还要留着让 NetClient 走 :signer 的 binder 路。
        if (SIGN_IN_SUBPROCESS_ONLY && !inSignerProcess()) {
            initError = "init suppressed in main process (SIGN_IN_SUBPROCESS_ONLY)";
            log("HgIso deny call=init reason=subprocess-only");
            return false;
        }
        // 会话级否决已改为有期限退避：过期自动放行，绝不把整个会话锁死在 builtin。
        if (sessionVetoUntilMs > 0L) {
            if (System.currentTimeMillis() < sessionVetoUntilMs) {
                return false;
            }
            clearSessionVeto("init-retry");
        }
        // G7：init 超时只进冷却，不做永久死刑。冷却期内若上一轮守护线程仍在跑，让本轮
        // 在限定预算内等它完成（同一时刻最多一条 init 在跑），过了冷却期才允许重开。
        if (lastInitTimeoutAt > 0L) {
            long sinceTimeout = System.currentTimeMillis() - lastInitTimeoutAt;
            if (sinceTimeout < INIT_RETRY_COOLDOWN_MS) {
                if (!initInFlight.get()) {
                    lastInitTimeoutAt = 0L;
                } else {
                    log("HgSignVeto reason=init-timeout-cooldown leftMs="
                            + (INIT_RETRY_COOLDOWN_MS - sinceTimeout)
                            + " pid=" + android.os.Process.myPid());
                    return false;
                }
            } else if (initInFlight.get()
                    && sinceTimeout < INIT_RETRY_COOLDOWN_MS * 3L) {
                // 上一轮 init worker 还活着：只在 3 倍冷却（24s）内等它，超过视作卡死僵尸放行重试。
                log("HgSignVeto reason=init-still-running-after-cooldown pid="
                        + android.os.Process.myPid());
                return false;
            } else {
                if (initInFlight.get()) {
                    log("HgSignVeto reason=init-stale-reset pid=" + android.os.Process.myPid());
                    initInFlight.set(false);
                }
                lastInitTimeoutAt = 0L;
            }
        }
        if (lastInitFailAt > 0L && !initialized
                && System.currentTimeMillis() - lastInitFailAt < INIT_FAIL_COOLDOWN_MS) {
            return false;
        }
        // 身份变了就重绑：应用启动时的 init 往往早于设备注册，绑的是官方兜底身份，
        // 若一直不重绑，native 头里嵌的 did 与 URL 里的 did 不一致，取流永远空体。
        final String wantDid = currentDid();
        final String wantIid = currentIid();
        if (initialized) {
            if (!wantDid.equals(boundDid) || !wantIid.equals(boundIid)) {
                log("IDENTITY rebind " + boundDid + " -> " + wantDid);
                boundDid = wantDid;
                boundIid = wantIid;
                // ★ 不能整链重初始化：MSManagerUtils.init 在同进程二次调用返回 false
                //（13:56 实测：rebind 后 msinit=false，bench 直接判失败）。官方换身份的做法
                // 就是 post-init setter，这里走同一条路，native 侧 boundDid 随之更新。
                markNativePending("identity-rebind");
                try {
                    applyIdentityToManager();
                } finally {
                    clearNativePending();
                }
            }
            return true;
        }
        if (!SIGN_INIT_TIMEOUT_ENABLED || SIGN_INIT_TIMEOUT_MS <= 0L) {
            // 开关关掉：回到旧行为 —— init 在调用线程里同步跑完，卡多久就等多久。
            return initSlow(ctx, wantDid, wantIid);
        }
        // G7：init 里的 loadLibrary / k3.a(16777219) / MSManagerUtils.init 全是原生调用，
        // 卡死（不是崩）时 Java 侧没有任何钩子能回收，SignerService 的 HandlerThread 就此
        // 吊住：后续每条 MSG_SIGN 排在队尾，主进程按 2.5s 判 binder 超时，累计 2 次就把整台
        // 机器永久停用（线上 200 空体的上游）。所以把 init 放到独立守护线程里跑，调用线程
        // 最多等 SIGN_INIT_TIMEOUT_MS，超时就当本会话否决：不记死亡、不停用，binder 线程
        // 照常回包，下次冷启动自动再试。
        if (!initInFlight.compareAndSet(false, true)) {
            log("HgSignVeto reason=init-inflight pid=" + android.os.Process.myPid());
            return initialized;
        }
        final Context ictx = ctx;
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    initSlow(ictx, wantDid, wantIid);
                } catch (Throwable ignore) {
                } finally {
                    initInFlight.set(false);
                }
            }
        }, "hg-ms-init");
        // 守护线程：init 若永久卡在 native，进程退出时也不会被它拖住。
        worker.setDaemon(true);
        long wt0 = System.currentTimeMillis();
        try {
            worker.start();
            worker.join(SIGN_INIT_TIMEOUT_MS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignore) {
        }
        long cost = System.currentTimeMillis() - wt0;
        if (worker.isAlive()) {
            // 超时不等于崩溃：只记退避时间戳（冷却后可重试），不置 hardUnsupported、不进死亡计数。
            lastInitTimeoutAt = System.currentTimeMillis();
            lastInitFailAt = lastInitTimeoutAt;
            vetoThisSession("init-timeout", INIT_RETRY_COOLDOWN_MS);
            log("HgSignVeto reason=init-timeout cost=" + cost + "ms limit=" + SIGN_INIT_TIMEOUT_MS
                    + "ms cooldownMs=" + INIT_RETRY_COOLDOWN_MS
                    + " pid=" + android.os.Process.myPid());
            return false;
        }
        lastInitTimeoutAt = 0L;
        if (!initialized) {
            lastInitFailAt = System.currentTimeMillis();
        } else {
            lastInitFailAt = 0L;
            clearSessionVeto("init-ok");
        }
        hlog("init wait cost=" + cost + "ms ok=" + initialized);
        return initialized;
    }

    /**
     * init 的实际执行体：dex → k3 → loadLibrary → k3.a(16777219) → MSManagerUtils.init → handle。
     *
     * <p>为什么这里不加 synchronized：G7 的限时路径要在守护线程里跑它；若它自己再抢类锁，
     * 持锁等结果的调用线程与工作线程会互相等死。互斥由 initInFlight（同一时刻只允许一个
     * init 进 native）与 lastInitTimeoutAt（超时后冷却一段时间再试）保证。
     */
    private static boolean initSlow(Context ctx, String wantDid, String wantIid) {
        boundDid = wantDid;
        boundIid = wantIid;
        long t0 = System.currentTimeMillis();
        if (initAnchorMs == 0L) initAnchorMs = t0;
        StringBuilder stages = new StringBuilder();
        // G4：进 native 前落盘「我在原生里」。init 里 loadLibrary、k3.a(16777219)、
        // MSManagerUtils.init 都是原生调用，真崩在这里，标记会残留下次启动，作为死亡证据。
        markNativePending("init");
        try {
            loadBuildConfigVersion();
            Context realApp = ctx.getApplicationContext();
            if (realApp == null) realApp = ctx;
            appContextRef = realApp;
            try {
                Class<?> appCls = Class.forName("com.dragon.read.app.App");
                java.lang.reflect.Method sc = appCls.getMethod("setContext", android.app.Application.class);
                sc.invoke(null, realApp);
            } catch (Throwable t) {
                log("App.setContext skip: " + t);
            }
            Context app = OfficialEnvContext.wrap(realApp);
            if (app == null) app = realApp;
            log("init ctx wrapper=" + app.getClass().getSimpleName() + " pkg=" + safePkg(app)
                    + " vc=" + officialVersionCode + " vn=" + officialVersionName);
            ClassLoader cl;
            try {
                cl = loadOfficialDex(app);
                stages.append("dex:").append(System.currentTimeMillis() - t0).append("ms;");
            } catch (Throwable t) {
                initError = "dex:" + t;
                log("dex FAIL " + Log.getStackTraceString(t));
                hlog("dex FAIL type=" + t.getClass().getName() + " msg=" + t.getMessage());
                // 缺注入的官方 dex 是**结构性缺失**（32 位包、或发版脚本没注入），
                // 重试一万次也一样，直接判本进程不支持 metasec。
                hardUnsupported = true;
                hlog("hardUnsupported=true reason=dexMissing");
                hlog("init false reason=dex type=" + t.getClass().getSimpleName());
                return false;
            }
            try {
                Class<?> k3 = Class.forName("ms.bd.c.k3", true, cl);
                Method a = k3.getDeclaredMethod("a",
                        int.class, int.class, long.class, String.class, Object.class);
                a.setAccessible(true);
                k3a = a;
                k3Class = k3;
                stages.append("k3rt:").append(System.currentTimeMillis() - t0).append("ms;");
                // F6：注册侧与使用侧必须是同一个 Class 对象（双 k3 崩溃的判别点）
                log("k3.cl=" + k3.hashCode() + " loader=" + k3.getClassLoader()
                        + " appLoader=" + MetasecSigner.class.getClassLoader());
            } catch (Throwable t) {
                initError = "k3rt:" + t;
                log("k3 lookup FAIL " + Log.getStackTraceString(t));
                hlog("init false reason=k3Lookup type=" + t.getClass().getSimpleName());
                return false;
            }
            try {
                hlogCapped("loadLibrary metasec_ml begin bits=" + abiBits());
                System.loadLibrary("metasec_ml");
                hlogCapped("loadLibrary metasec_ml ok");
                // 给 libmetasec_ml 的 RegisterNatives 留准备时间（官方 JNI_OnLoad 是
                // 异步起线程做初始化的，立刻调用会 UnsatisfiedLinkError；超 2s 即判失败）
                long dl0 = System.currentTimeMillis();
                boolean regOk = false;
                while (System.currentTimeMillis() - dl0 < 2000L) {
                    try {
                        k3a.invoke(null, 67108867, 0, 0L, null, null);
                        regOk = true;
                        break;
                    } catch (Throwable probe) {
                        Throwable c = probe;
                        while (c.getCause() != null) c = c.getCause();
                        if (!(c instanceof UnsatisfiedLinkError)) {
                            regOk = true;
                            break;
                        }
                        Thread.sleep(100L);
                    }
                }
                stages.append("probe:").append(regOk).append(":").append(System.currentTimeMillis() - dl0).append("ms;");
                log("register-natives probe=" + regOk);
                log("k3LoadedNative=" + regOk + " collectMode=" + collectMode());
                hlog("register-natives probe=" + regOk
                        + " cost=" + (System.currentTimeMillis() - dl0) + "ms");
                if (!regOk) {
                    initError = "RegisterNatives probe timeout(2s)";
                    log("k3.a still Unresolved after 2s -> native never registered");
                    hlog("init false reason=registerNativesTimeout");
                    return false;
                }
            } catch (Throwable t) {
                initError = "loadLibrary:" + t;
                log("loadLibrary FAIL " + Log.getStackTraceString(t));
                hlog("loadLibrary FAIL type=" + t.getClass().getName() + " msg=" + t.getMessage());
                // 32 位包没有 libmetasec_ml.so：同样是结构性缺失。
                hardUnsupported = true;
                hlog("hardUnsupported=true reason=loadLibrary");
                hlog("init false reason=loadLibrary");
                return false;
            }
            pinV2Context(cl, app, "preNativeInit");
            try {
                hsent("init begin stage=k3.a(16777219) bits=" + abiBits());
                Object r = k3a.invoke(null, 16777219, 0, 0L, null, app);
                stages.append("ninit:").append(r).append(";");
                log("k3.a(16777219)=" + r);
                hlog("k3.a(16777219)=" + r);
            } catch (Throwable t) {
                initError = "nativeinit:" + t;
                log("k3.a(16777219) FAIL " + Log.getStackTraceString(t));
                hlog("k3.a(16777219) FAIL type=" + t.getClass().getName() + " msg=" + t.getMessage());
                hlog("init false reason=nativeInit");
                return false;
            }
            boolean ok;
            try {
                hsent("init begin stage=MSManagerUtils.init bits=" + abiBits());
                ok = initMs(app, cl, stages);
            } catch (Throwable t) {
                initError = "msInit:" + Log.getStackTraceString(t);
                log("MSManagerUtils.init FAIL " + Log.getStackTraceString(t));
                hlog("MSManagerUtils.init FAIL type=" + t.getClass().getName()
                        + " msg=" + t.getMessage());
                hlog("init false reason=msInitThrow");
                return false;
            }
            stages.append("msinit:").append(ok).append(";");
            log("MSManagerUtils.init=" + ok);
            hlog("MSManagerUtils.init=" + ok + " collectMode=" + collectMode());
            pinV2Context(cl, app, "postMsInit");
            if (!ok) {
                initError = "MSManagerUtils.init=false";
                hlog("init false reason=msInitFalse");
                return false;
            }
            try {
                Object h = k3a.invoke(null, 67108866, 0, 0L, null, null);
                handle = (h instanceof Number) ? ((Number) h).longValue() : 0L;
                stages.append("handle:").append(handle).append(";");
            } catch (Throwable t) {
                log("handle FAIL " + Log.getStackTraceString(t));
            }
            try {
                Class<?> u = Class.forName("com.bytedance.mobsec.metasec.ml.MSManagerUtils", true, cl);
                sdkVersion = String.valueOf(u.getMethod("versionInfo").invoke(null));
            } catch (Throwable ignore) {
            }
            pinOfficialVersionIdentity(cl, "initDone");
            initialized = true;
            apListReady = true;
            apListReadyElapsed = System.currentTimeMillis() - initAnchorMs;
            log("[READY] apListReady=true immediately after init (shouldCollectApList=false)");
            // 就绪判定翻转的这一刻立刻落盘：主进程的 isApListReady() 只看这个文件，
            // 晚一个 binder 往返才写，首播那次仍会读到 false 而白白走 builtin。
            publishApReady(true, "init-done");
            initError = null;
            stageLog = stages.toString();
            log("INIT DONE " + stageLog + " sdk=" + sdkVersion);
            hlog("INIT DONE " + stageLog + " sdk=" + sdkVersion);
        final ClassLoader clF = cl;
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() { armProbe(clF, "A12s"); }
        }, 12000L);
            kickEventSequence(cl);
            armSwitchManager(cl);
            pinOfficialVersionIdentity(cl, "preReturn");
            return true;
        } catch (Throwable t) {
            initError = t.getClass().getSimpleName() + ":" + t.getMessage();
            log("init FAIL " + Log.getStackTraceString(t));
            hlog("init false reason=throw " + t.getClass().getName() + ":" + t.getMessage());
            return false;
        } finally {
            // 正常返回或抛异常都要清标记；只有进程被 native 带走才清不掉，那就是死亡证据。
            clearNativePending();
        }
    }

    /**
     * 产出安全头（6 个）。完全照抄官方
     * com.bytedance.frameworks.baselib.network.http.NetworkParams.tryAddSecurityFactor：
     *  http  分支：k3.a(50331649, 0, handle, url, String[]{k1,v1,k2,v2,...})
     *  https 分支：headers 追加 dec("e98f5f",{65,9,103}) 与 url 后
     *              k3.a(100663297, 0, handle, null, String[]{...,const,url})
     * 失败返回 null（上层回退自研）。
     */
    public static synchronized Map<String, String> sign(String url, Map<String, String> headers, byte[] body) {
        if (signDisabled() || sessionVetoed()) return null;
        // 最后一道闸：主进程直连 native 是本机唯一的「点播放就闪退」来源。
        // 任何绕过 MetasecIso 的调用都在这里被打回，只留 logcat/AppLog 证据。
        if (SIGN_IN_SUBPROCESS_ONLY && !inSignerProcess()) {
            initError = "sign suppressed in main process (SIGN_IN_SUBPROCESS_ONLY)";
            log("HgIso deny call=sign reason=subprocess-only");
            return null;
        }
        Method a = k3a;
        if (!initialized || a == null || url == null) return null;
        long hh = realHandle();
        if (hh == 0L) hh = handle;
        if (hh == 0L) {
            log("sign: handle==0, abort");
            return null;
        }
        // Official arrStrict = [k1, v1, ..., kn, vn] (no security headers, no "URL" tail).
        java.util.ArrayList<String> listS = new java.util.ArrayList<>();
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey() != null && e.getValue() != null && !isSecurityHeaderName(e.getKey())) {
                    listS.add(e.getKey());
                    listS.add(e.getValue());
                }
            }
        }
        String[] arrStrict = listS.toArray(new String[0]);
        String[] arrWithUrl = java.util.Arrays.copyOf(arrStrict, arrStrict.length + 2);
        arrWithUrl[arrStrict.length] = "URL";
        arrWithUrl[arrStrict.length + 1] = url;
        log("sign url=" + url + " strictPairs=" + (arrStrict.length / 2) + " h=" + hh);
        // 每次签名一行（线上要能数出「签了几次、每次几对头、体多大」）
        final int seq = signSeq.incrementAndGet();
        hlog("sign attempt=" + seq + " pairs=" + (arrStrict.length / 2)
                + " len=" + (body == null ? 0 : body.length)
                + " bits=" + abiBits());

        // Official branch (a): http/https branch k3.a(50331649, 0, h5Handle, url, arrStrict)
        Map<String, String> mA = null;
        log("sign official try=50331649");
        try {
            // 崩溃哨兵：进 native 之前同步落盘（write+flush+fsync）。native 段把进程带走后，
            // 日志里这一行就是最后现场：能看出断在第几次签名、哪个 branch。
            hsent("sign begin id=" + seq
                    + " ts=" + System.currentTimeMillis()
                    + " bits=" + abiBits()
                    + " stage=50331649");
            // G4：进 native 前落盘「我现在在原生里」；正常返回 finally 里删掉。
            // 进程被这段 native 带走时删不掉，残留文件就是父进程判定「原生死亡」的证据。
            markNativePending("sign:" + seq + ":50331649");
            Object r = a.invoke(null, 50331649, 0, hh, url, arrStrict);
            mA = pairsToMap(r, "official_50331649", System.currentTimeMillis());
            hlog("sign branch=50331649 security=" + isSecurity(mA)
                    + " pairs=" + (mA == null ? 0 : mA.size()));
            if (isSecurity(mA)) {
                mA = applyMedusaFix(mA, url);
                dumpHeaders("official_50331649", mA);
                return cleanSecurityHeaders(mA);
            }
        } catch (Throwable t) {
            log("sign[50331649] FAIL " + Log.getStackTraceString(t));
        } finally {
            clearNativePending();
        }

        // Official branch (b): k3.a(100663297, 0, h5Handle, null, [...arrStrict, "URL", url])
        // Tried when (a) lacks X-Medusa or lacks any of the 6 official security headers.
        // 纯 32 位 native 上这条分支是 SIGSEGV 死点（MI PAD 21/21 次启动全灭，且 2.1.2
        // 从未调用过它）。放行条件收敛到 allowBranchB()：32 位只有「:signer 子进程内 +
        // SIGN_ALLOW_32BIT_BRANCH_B_IN_SUBPROCESS」才试，主进程恒不试。崩在子进程里只丢
        // 一次签名（MetasecIso 按 binder 死亡记一次账），崩在主进程里是播放器陪葬。
        if (!allowBranchB()) {
            initError = "sign: 32bit skips k3.a(100663297)";
            log("HgPairsGate branch=100663297 skipped reason=32bit-abi inSignerProcess="
                    + inSignerProcess());
            return null;
        }
        // 崩溃隔离：mB/bErr 提到 try 外，Throwable 与 null 都只落在这一层，catch 里不再改变
        // 整次签名的结论（不置死、不记账）—— 落到下面统一收口，仍由 6 对硬门槛决定发不发。
        Map<String, String> mB = null;
        String bErr = null;
        long tB = System.currentTimeMillis();
        try {
            log("sign official try=100663297");
            // branch (b) 的哨兵单独打：线上要能确认 0x6000001(k3.a(100663297)) 到底有没有被调用过
            hsent("sign begin id=" + seq
                    + " ts=" + System.currentTimeMillis()
                    + " bits=" + abiBits()
                    + " stage=100663297");
            markNativePending("sign:" + seq + ":100663297");
            Object r = a.invoke(null, 100663297, 0, hh, null, arrWithUrl);
            mB = pairsToMap(r, "official_100663297", tB);
            hlog("sign branch=100663297 security=" + isSecurity(mB)
                    + " pairs=" + (mB == null ? 0 : mB.size()));
            if (isSecurity(mB)) {
                mB = applyMedusaFix(mB, url);
                dumpHeaders("official_100663297", mB);
                log("HgBranchB ok=1 pairs=" + mB.size()
                        + " cost=" + (System.currentTimeMillis() - tB) + "ms next=send");
                return cleanSecurityHeaders(mB);
            }
        } catch (Throwable t) {
            bErr = t.getClass().getName() + ": " + t.getMessage();
            log("sign[100663297] FAIL " + Log.getStackTraceString(t));
        } finally {
            clearNativePending();
        }
        // 单行足迹（线上只拿得到 applog.txt）：ok= native 是否正常返回了非空头块，
        // pairs= 实际拿到几对，cost= 这条分支烧了多少毫秒（2.5s binder 预算的现场依据），
        // next=6 表示还差 6 对门槛 —— 由上层 gate / 自研链决定发不发，这里不判死。
        int costB = (int) (System.currentTimeMillis() - tB);
        int pairsB = mB == null ? 0 : mB.size();
        log("HgBranchB ok=" + (bErr == null && pairsB > 0 ? 1 : 0)
                + " pairs=" + pairsB
                + " cost=" + costB + "ms"
                + " next=6 fallback=A"
                + (bErr == null ? "" : " err=" + bErr));

        // Never fall back to frameSign(33554442), monitor http_sign_gen_all(131074) or featureHash(0x2000006).
        initError = "sign: no complete security headers (need="
                + (PAIRS_GATE_ABI_AWARE && is32bitAbi() ? "3of6@32bit" : "6of6@64bit")
                + ", official 50331649 only)";
        log("sign FAILED official branches only: hasMedusaA=" + (mA != null && getHeaderIgnoreCase(mA, "X-Medusa") != null));
        hlog("sign FAIL id=" + seq + " both branches no 6 security headers bits="
                + abiBits());
        return null;
    }

    private static boolean isSecurityHeaderName(String k) {
        return k.equalsIgnoreCase("X-Argus") || k.equalsIgnoreCase("X-Gorgon")
                || k.equalsIgnoreCase("X-Helios") || k.equalsIgnoreCase("X-Khronos")
                || k.equalsIgnoreCase("X-Ladon") || k.equalsIgnoreCase("X-Medusa");
    }

    /** Full 6 official security headers required (case-insensitive), must include Medusa & Helios. */
    private static boolean isSecurity(Map<String, String> m) {
        if (m == null) return false;
        // ABI 感知降级：纯 32 位 native 只产 5 头（实测缺 Khronos 或 Ladon），六头硬门槛会
        // 把请求顶进 k3.a(100663297) —— 那条分支在这类机型上必崩。32 位放宽成
        // 「Medusa/Helios/Gorgon 三头非空」，与 NetClient 侧 msSigned 判定同源、口径一致。
        if (PAIRS_GATE_ABI_AWARE && is32bitAbi()) {
            boolean ok = nonEmptyHeader(m, "X-Medusa")
                    && nonEmptyHeader(m, "X-Helios")
                    && nonEmptyHeader(m, "X-Gorgon");
            log("HgPairsGate mode=32bit-relaxed have=" + securityCount(m)
                    + " need=3(medusa,helios,gorgon) ok=" + ok);
            return ok;
        }
        String[] req = {"X-Argus", "X-Gorgon", "X-Helios", "X-Khronos", "X-Ladon", "X-Medusa"};
        for (String n : req) {
            if (!nonEmptyHeader(m, n)) {
                log("HgPairsGate mode=64bit-strict have=" + securityCount(m) + " miss=" + n);
                return false;
            }
        }
        return true;
    }

    private static boolean nonEmptyHeader(Map<String, String> m, String name) {
        String v = getHeaderIgnoreCase(m, name);
        return v != null && !v.isEmpty();
    }

    /** 6 个官方安全头里有几个非空（只用于日志计数）。 */
    private static int securityCount(Map<String, String> m) {
        String[] names = {"X-Argus", "X-Gorgon", "X-Helios", "X-Khronos", "X-Ladon", "X-Medusa"};
        int n = 0;
        for (String s : names) {
            if (nonEmptyHeader(m, s)) n++;
        }
        return n;
    }

    private static String getHeaderIgnoreCase(Map<String, String> m, String name) {
        if (m == null) return null;
        for (Map.Entry<String, String> e : m.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) return e.getValue();
        }
        return null;
    }

    private static Map<String, String> cleanSecurityHeaders(Map<String, String> m) {
        String[] names = {"X-Argus", "X-Gorgon", "X-Helios", "X-Khronos", "X-Ladon", "X-Medusa"};
        Map<String, String> out = new HashMap<>();
        for (String n : names) {
            String v = getHeaderIgnoreCase(m, n);
            if (v != null) out.put(n, v);
        }
        return out;
    }

    private static Map<String, String> applyMedusaFix(Map<String, String> m, String url) {
        if (!MEDUSA_FIX_ENABLED || m == null) return m;
        try {
            Map<String, String> out = new java.util.LinkedHashMap<String, String>(m);
            String mkey = null;
            for (String k : out.keySet()) {
                if (k != null && "x-medusa".equalsIgnoreCase(k)) { mkey = k; break; }
            }
            if (mkey != null && out.get(mkey) != null) {
                String fixed = MedusaFixer.fixMedusaTag10(out.get(mkey), url);
                if (fixed != null && !fixed.isEmpty()) {
                    boolean changed = !fixed.equals(out.get(mkey));
                    out.put(mkey, fixed);
                    if (changed) log("MedusaFixer tag10 applied (len=" + fixed.length() + ")");
                }
            }
            return out;
        } catch (Throwable t) {
            log("MedusaFixer skip: " + t);
            return m;
        }
    }

    private static void pinV2Context(ClassLoader cl, Context app, String tag) {
        try {
            Class<?> v2 = Class.forName("ms.bd.c.v2", true, cl);
            Object inst = v2.getField("b").get(null);
            v2.getField("a").set(inst, app);
            log("v2.b.a set (" + tag + ") pkg=" + safePkg(app));
        } catch (Throwable t) {
            log("pinV2Context(" + tag + ") fail: " + t);
        }
    }

    /** Must force Class.forName(..., true, cl) BEFORE setting fields so <clinit> does not reset q.a=-1 / q.b="". */
    private static void pinOfficialVersionIdentity(ClassLoader cl, String tag) {
        try {
            ClassLoader useCl = cl != null ? cl : MetasecSigner.class.getClassLoader();
            Class<?> q = Class.forName("ms.bd.c.q", true, useCl);
            try { q.getField("a").setInt(null, officialVersionCode); } catch (Throwable t) { log("q.a set skip: " + t); }
            try { q.getField("b").set(null, officialVersionName); } catch (Throwable t) { log("q.b set skip: " + t); }
            int ra = -999; Object rb = null;
            try { ra = q.getField("a").getInt(null); } catch (Throwable ignored) {}
            try { rb = q.getField("b").get(null); } catch (Throwable ignored) {}
            log("q.a/q.b pinned (" + tag + "): readback a=" + ra + " b=" + rb
                    + " (target " + officialVersionCode + "/" + officialVersionName + ")");
            pinV2Context(useCl, appContextRef, "qpin-" + tag);
        } catch (Throwable t) {
            log("pinOfficialVersionIdentity(" + tag + ") fail: " + t);
        }
    }

    private static void loadBuildConfigVersion() {
        try {
            Class<?> bc = Class.forName("com.houg.tv.BuildConfig");
            try {
                Object v = bc.getField("METASEC_VC").get(null);
                if (v instanceof Number && ((Number) v).intValue() > 0) officialVersionCode = ((Number) v).intValue();
            } catch (Throwable ignored) {}
            try {
                Object v = bc.getField("METASEC_VN").get(null);
                if (v instanceof String && !((String) v).isEmpty()) officialVersionName = (String) v;
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
        log("officialVersion loaded: vc=" + officialVersionCode + " vn=" + officialVersionName);
    }

    private static String safePkg(Context c) {
        try { return c == null ? "null" : c.getPackageName(); } catch (Throwable t) { return "err"; }
    }

    private static void dumpHeaders(String tag, Map<String, String> m) {
        try {
            String[] names = {"X-Argus", "X-Gorgon", "X-Helios", "X-Khronos", "X-Ladon", "X-Medusa"};
            StringBuilder sb = new StringBuilder("hdrs[" + tag + "]");
            for (String n : names) {
                String v = m.get(n);
                if (v == null) { sb.append(' ').append(n).append("=ABSENT"); continue; }
                int bl = -1;
                try { bl = android.util.Base64.decode(v, android.util.Base64.DEFAULT).length; } catch (Throwable ig) {}
                sb.append(' ').append(n).append('=').append(v).append(" (b64=").append(v.length())
                  .append(" raw=").append(bl).append(')');
            }
            log(sb.toString());
        } catch (Throwable t) {
            log("dumpHeaders FAIL " + t);
        }
    }

    /** 读官方 b3.a（h5 实例）的 long a 字段（NetworkParams 回调里真正传给 native 的句柄）。 */
    private static long realHandle() {
        try {
            ClassLoader cl = k3Class != null ? k3Class.getClassLoader() : MetasecSigner.class.getClassLoader();
            Class<?> b3 = Class.forName("ms.bd.c.b3", true, cl);
            Object h5inst = b3.getField("a").get(null);
            long v = h5inst.getClass().getField("a").getLong(h5inst);
            if (v != 0L) return v;
        } catch (Throwable t) {
            log("realHandle h5.a fail " + t + " -> native session handle");
        }
        return handle;
    }

    /** k3.a(16777217,0,0,key,salt) 官方字符串解密原语。 */
    /** diagnostics: expose native string decrypt to confirm gate conditions. */
    public static String decPublic(String key, byte[] salt) {
        return dec(key, salt);
    }

    private static String dec(String key, byte[] salt) {
        try {
            Object o = k3a.invoke(null, 16777217, 0, 0L, key, salt);
            return o == null ? null : String.valueOf(o);
        } catch (Throwable t) {
            log("dec(" + key + ") FAIL " + t);
            return null;
        }
    }

    /** 兼容旧入口：不带请求头。 */
    public static synchronized Map<String, String> sign(String url, byte[] body) {
        return sign(url, null, body);
    }

    /**
     * 专项探针：单独跑官方 frameSign 矩阵 k3.a(33554442, flag, handle, str, null)，
     * 不受 0x3000001 早退影响。flag=0/1 × str={path, path+query, fullUrl} × handle={native session}。
     * 全量打印返回的键值对（含长度），用于判断它是否产 Helios/Medusa。
     */
    /** Disabled: frameSign (33554442) produces frametype/lid non-security headers and pollutes native state. */
    public static synchronized Map<String, String> probeFrameSign(String url) {
        log("probeFrameSign disabled (non-official 33554442 branch removed)");
        return null;
    }

    private static boolean hasHeliosOrMedusa(Map<String, String> m) {
        for (String k : m.keySet()) {
            if (k == null) continue;
            String lk = k.toLowerCase();
            if (lk.contains("helios") || lk.contains("medusa")) return true;
        }
        return false;
    }

    private static Map<String, String> pairsToMap(Object r, String tag, long t0) {
        log("sign[" + tag + "] -> " + (r == null ? "null" : r.getClass().getName())
                + " @" + (System.currentTimeMillis() - t0) + "ms");
        StringBuilder sb = new StringBuilder();
        Map<String, String> out = new HashMap<>();
        if (r instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) r).entrySet()) {
                Object k = e.getKey(), v = e.getValue();
                if (k == null || v == null) continue;
                String s = String.valueOf(v);
                out.put(String.valueOf(k), s);
                sb.append(k).append('=').append(s, 0, Math.min(30, s.length())).append(' ');
            }
        } else if (r instanceof String[]) {
            String[] kv = (String[]) r;
            for (int i = 0; i + 1 < kv.length; i += 2) {
                if (kv[i] == null) continue;
                String s = kv[i + 1] == null ? "" : kv[i + 1];
                out.put(kv[i], s);
                sb.append(kv[i]).append('=').append(s, 0, Math.min(30, s.length())).append(' ');
            }
        }
        if (out.isEmpty()) {
            initError = "sign[" + tag + "]: no pairs (" + (r == null ? "null" : r.getClass().getName()) + ")";
            return null;
        }
        log("hdrs[" + tag + "]: " + sb);
        return out;
    }

    private static void invokeIfHas(Class<?> cls, Object target, String name, String arg) {
        try {
            cls.getMethod(name, String.class).invoke(target, arg);
        } catch (Throwable t) {
            log("builder." + name + " skip: " + t);
        }
    }

    /** 官方 e3 的初始化：MSConfig$Builder(appID, license) -> setClientType(0) -> build -> init。 */
    private static boolean initMs(Context app, ClassLoader cl, StringBuilder stages) throws Exception {
        Class<?> builder = Class.forName("com.bytedance.mobsec.metasec.ml.MSConfig$Builder", true, cl);
        Object b;
        try {
            b = builder.getConstructor(String.class, String.class, int.class)
                    .newInstance(OFFICIAL_APP_ID, LICENSE, collectMode());
            stages.append("ctor3:true;");
        } catch (Throwable t) {
            b = builder.getConstructor(String.class, String.class)
                    .newInstance(OFFICIAL_APP_ID, LICENSE);
            stages.append("ctor3:false;");
        }
        // Strictly follow official e3 Builder setter set & order:
        // setClientType -> setChannel -> setMsSettingConfig -> setFetchedDidInterface
        // -> setMsComplianceScene -> setFetchAppSettingsByKeyInterface -> setCheckAppSettingsUpdatedInterface -> build
        builder.getMethod("setClientType", int.class).invoke(b, 0);
        builder.getMethod("setChannel", String.class).invoke(b, "ry_hongguo_offlinestore_11");

        // 1) IMsSettingConfig
        try {
            Class<?> scItf = Class.forName("com.bytedance.mobsec.metasec.ml.MSConfig$Builder$IMsSettingConfig", true, cl);
            Object scProxy = java.lang.reflect.Proxy.newProxyInstance(scItf.getClassLoader(), new Class<?>[]{scItf},
                    new java.lang.reflect.InvocationHandler() {
                        @Override public Object invoke(Object proxy, java.lang.reflect.Method m, Object[] args) {
                            if (m.getDeclaringClass() == Object.class) return objectMethod(proxy, m, args, "IMsSettingConfig");
                            if ("getMsSettingConfig".equals(m.getName()) || m.getReturnType() == String.class) {
                                return "fidhWm1xcXVha3ZaZnF3aSc/cXdwYCknYVp2bGJrczBaZnF3aSc/cXdwYCknYVprZHNsWmZxd2knP2NkaXZgeA==";
                            }
                            return defaultReturn(m);
                        }
                    });
            builder.getMethod("setMsSettingConfig", scItf).invoke(b, scProxy);
            stages.append("scfg:true;");
        } catch (Throwable t) {
            stages.append("scfg:false;");
            log("setMsSettingConfig skip: " + t);
        }

        // 2) IFetchedDid -> String
        try {
            Class<?> didItf = Class.forName("com.bytedance.mobsec.metasec.ml.MSConfig$Builder$IFetchedDid", true, cl);
            Object didProxy = java.lang.reflect.Proxy.newProxyInstance(didItf.getClassLoader(), new Class<?>[]{didItf},
                    new java.lang.reflect.InvocationHandler() {
                        @Override public Object invoke(Object proxy, java.lang.reflect.Method m, Object[] args) {
                            if (m.getDeclaringClass() == Object.class) return objectMethod(proxy, m, args, "IFetchedDid");
                            if (m.getReturnType() == String.class) {
                                log("DID intf " + m.getName() + " -> " + boundDid);
                                return boundDid;
                            }
                            return defaultReturn(m);
                        }
                    });
            builder.getMethod("setFetchedDidInterface", didItf).invoke(b, didProxy);
            stages.append("did:true;");
        } catch (Throwable t) {
            stages.append("did:false;");
            log("setFetchedDidInterface skip: " + t);
        }

        // 3) IMsComplianceScene -> shouldCollectApList=false; onApListResult log only
        try {
            Class<?> csItf = Class.forName("com.bytedance.mobsec.metasec.ml.MSConfig$Builder$IMsComplianceScene", true, cl);
            Object csProxy = java.lang.reflect.Proxy.newProxyInstance(csItf.getClassLoader(), new Class<?>[]{csItf},
                    new java.lang.reflect.InvocationHandler() {
                        @Override public Object invoke(Object proxy, java.lang.reflect.Method m, Object[] args) {
                            if (m.getDeclaringClass() == Object.class) return objectMethod(proxy, m, args, "IMsComplianceScene");
                            if ("shouldCollectApList".equals(m.getName())) {
                                log("COMPLIANCE shouldCollectApList -> false");
                                return Boolean.FALSE;
                            }
                            if ("onApListResult".equals(m.getName())) {
                                log("COMPLIANCE onApListResult (log only)");
                                return defaultReturn(m);
                            }
                            log("COMPLIANCE " + m.getName());
                            return defaultReturn(m);
                        }
                    });
            builder.getMethod("setMsComplianceScene", csItf).invoke(b, csProxy);
            stages.append("compl:true;");
        } catch (Throwable t) {
            stages.append("compl:false;");
            log("setMsComplianceScene skip: " + t);
        }

        // 4) IFetchAppSettingsByKey + 5) ICheckAppSettingsUpdated
        try {
            Class<?> fetchItf = Class.forName("com.bytedance.mobsec.metasec.ml.MSConfig$Builder$IFetchAppSettingsByKey", true, cl);
            Class<?> chkItf = Class.forName("com.bytedance.mobsec.metasec.ml.MSConfig$Builder$ICheckAppSettingsUpdated", true, cl);
            Object fetchProxy = java.lang.reflect.Proxy.newProxyInstance(fetchItf.getClassLoader(), new Class<?>[]{fetchItf},
                    new java.lang.reflect.InvocationHandler() {
                        @Override public Object invoke(Object proxy, java.lang.reflect.Method m, Object[] args) {
                            if (m.getDeclaringClass() == Object.class) return objectMethod(proxy, m, args, "IFetchAppSettingsByKey");
                            String key = args != null && args.length > 0 && args[0] != null ? String.valueOf(args[0]) : "";
                            log("APPSETTINGS fetch key=" + key);
                            if ("ms_settings_prefix_8".equals(key)) {
                                return "{\"type\":0,\"value\":1}";
                            }
                            if (m.getReturnType() == String.class) return null;
                            return defaultReturn(m);
                        }
                    });
            Object chkProxy = java.lang.reflect.Proxy.newProxyInstance(chkItf.getClassLoader(), new Class<?>[]{chkItf},
                    new java.lang.reflect.InvocationHandler() {
                        @Override public Object invoke(Object proxy, java.lang.reflect.Method m, Object[] args) {
                            if (m.getDeclaringClass() == Object.class) return objectMethod(proxy, m, args, "ICheckAppSettingsUpdated");
                            log("APPSETTINGS checkUpdated -> false");
                            if (m.getReturnType() == boolean.class) return Boolean.FALSE;
                            return defaultReturn(m);
                        }
                    });
            builder.getMethod("setFetchAppSettingsByKeyInterface", fetchItf).invoke(b, fetchProxy);
            builder.getMethod("setCheckAppSettingsUpdatedInterface", chkItf).invoke(b, chkProxy);
            appSetFetcher = fetchProxy;
            appSetChecker = chkProxy;
            stages.append("appset:true;");
            log("MSARM fetch(ms_settings_prefix_8 only) checkUpdated=false did=" + boundDid);
        } catch (Throwable t) {
            stages.append("appset:false;");
            log("appsettings intf skip: " + t);
        }

        Object cfg = builder.getMethod("build").invoke(b);
        stages.append("cfg:").append(cfg != null).append(";");
        Class<?> cfgCls = Class.forName("com.bytedance.mobsec.metasec.ml.MSConfig", true, cl);
        Class<?> utils = Class.forName("com.bytedance.mobsec.metasec.ml.MSManagerUtils", true, cl);
        msUtilsClass = utils;
        Object r = utils.getMethod("init", Context.class, cfgCls).invoke(null, app, cfg);
        log("init(" + OFFICIAL_APP_ID + ")=" + r);
        if (COMPLIANCE_MODE != 0) {
            try {
                Object m3 = utils.getMethod("get", String.class).invoke(null, OFFICIAL_APP_ID);
                if (m3 != null && !(m3 instanceof Boolean)) {
                    m3.getClass().getMethod("setCollectMode", int.class).invoke(m3, collectMode());
                }
            } catch (Throwable t) {
                log("COLLECTMODE fail " + t);
            }
        }
        pinOfficialVersionIdentity(cl, "initMsPost");

        // Post-init did binding on MSManager (official instance methods, keeps URL did == native did).
        try {
            Object mgr2 = utils.getMethod("get", String.class).invoke(null, OFFICIAL_APP_ID);
            if (mgr2 != null && !(mgr2 instanceof Boolean)) {
                Class<?> mc = mgr2.getClass();
                String[][] sv = {
                        {"setDeviceID", boundDid},
                        {"setInstallID", boundIid},
                        {"setBDDeviceID", boundDid}
                };
                StringBuilder sok = new StringBuilder();
                for (int i = 0; i < sv.length; i++) {
                    try {
                        mc.getMethod(sv[i][0], String.class).invoke(mgr2, sv[i][1]);
                        sok.append(sv[i][0]).append("=ok;");
                    } catch (Throwable t) {
                        sok.append(sv[i][0]).append("=FAIL;");
                    }
                }
                stages.append("mgrset:").append(sok);
                log("MSManager post-init setters: " + sok);
            }
        } catch (Throwable t) {
            log("MSManager post-init fail " + t);
        }
        return r instanceof Boolean && (Boolean) r;
    }

    private static Object objectMethod(Object proxy, java.lang.reflect.Method m, Object[] args, String tag) {
        String n = m.getName();
        if ("toString".equals(n)) return "MsProxy[" + tag + "]";
        if ("hashCode".equals(n)) return Integer.valueOf(System.identityHashCode(proxy));
        if ("equals".equals(n)) return Boolean.valueOf(proxy == (args != null && args.length > 0 ? args[0] : null));
        return defaultReturn(m);
    }

    private static Object defaultReturn(java.lang.reflect.Method m) {
        Class<?> rt = m.getReturnType();
        if (rt == void.class) return null;
        if (rt == boolean.class) return Boolean.FALSE;
        if (rt == long.class) return Long.valueOf(0L);
        if (rt == int.class || rt == short.class || rt == byte.class || rt == char.class) return Integer.valueOf(0);
        if (rt == float.class) return Float.valueOf(0f);
        if (rt == double.class) return Double.valueOf(0d);
        return null;
    }

    private static ClassLoader loadOfficialDex(Context app) throws Exception {
        ClassLoader mine = MetasecSigner.class.getClassLoader();
        try {
            Class.forName("ms.bd.c.k3", false, mine);
            hlogCapped("dexL=1 (k3 in app dexPathList; InMemoryDexClassLoader 不使用)");
            return mine;
        } catch (ClassNotFoundException ignore) {
        }
        hlogCapped("dexL=2 (k3 NOT in dexPathList: 安装包缺 classes4.dex)");
        if (!ALLOW_INMEMORY_DEX) {
            throw new IllegalStateException(
                    "k3 不在 dexPathList 且 InMemoryDexClassLoader 回退已被禁用(F1)；请用 build_install.ps1 注入 classes4.dex");
        }
        InputStream in = null;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            in = app.getAssets().open(DEX_ASSET);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        } finally {
            if (in != null) in.close();
        }
        byte[] dex = bos.toByteArray();
        log("dex bytes=" + dex.length);
        ClassLoader cl = new InMemoryDexClassLoader(ByteBuffer.wrap(dex), mine);
        dexLoader = cl;
        Class.forName("ms.bd.c.k3", true, cl);
        return cl;
    }

    private static void log(String s) {
        Log.i(TAG, s);
        if (critical(s)) {
            try {
                com.houg.tv.util.AppLog.INSTANCE.d(TAG, s);
            } catch (Throwable ignore) {
            }
        }
    }

    /**
     * HgSigner 关键打点：logcat + AppLog 双写，正文行首统一 "HgSigner " 前缀。
     *
     * <p>为什么必须进 AppLog：init/sign 现在跑在 :signer 子进程里，线上只能拿到用户主动上传
     * 的 applog.txt，没有 logcat。此前只有 {@link #critical} 白名单里那几行进 AppLog，
     * dexL / loadLibrary / register-natives / 各 return false 分支在线上全是空白
     * ——2.1.6.4(220) 的真机日志就是「一行 metasec 都没有」。
     */
    private static void hlog(String s) {
        Log.i(TAG, "HgSigner " + s);
        try {
            com.houg.tv.util.AppLog.INSTANCE.d(TAG, "HgSigner " + s);
        } catch (Throwable ignore) {
        }
    }

    /** 普通步骤打点：单次 init 限 [MAX_INIT_HLOG] 行，超了只落一条截断标记。 */
    private static void hlogCapped(String s) {
        int n = initHlogLines.incrementAndGet();
        if (n <= MAX_INIT_HLOG) {
            hlog(s);
        } else if (n == MAX_INIT_HLOG + 1) {
            hlog("init 打点已到 " + MAX_INIT_HLOG + " 行上限，后续明细仅 logcat");
        }
    }

    /**
     * 崩溃哨兵：进 native 之前同步落盘（fsync），进程被 native 段带走后这行就是最后现场。
     *
     * <p>与 {@link #hlog} 的区别：哨兵不过 20 行上限、不经过内存缓冲，主进程里退化成普通 append。
     */
    private static void hsent(String s) {
        try {
            com.houg.tv.util.AppLog.INSTANCE.signerSentinel("HgSigner " + s);
        } catch (Throwable ignore) {
        }
    }

    /** 当前进程位数（32/64）。metasec 两套 so 是分开的，32 位缺 dex 只有这一条线索。 */
    private static int abiBits() {
        try {
            return com.houg.tv.util.AppLog.INSTANCE.abiBits();
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 只让启动/初始化/身份变更加进 AppLog，签名探测明细仅留 logcat。 */
    private static boolean critical(String s) {
        return s.startsWith("SIGNER-SVC") || s.startsWith("SIGNER-RESET")
                || s.startsWith("INIT DONE") || s.startsWith("init FAIL")
                || s.startsWith("HgSignSentinel")
                || s.startsWith("SIGN-DISABLED")
                || s.startsWith("MSManagerUtils.init=") || s.startsWith("IDENTITY ")
                || s.startsWith("[READY]") || s.startsWith("[EV]") || s.startsWith("[BLOB]")
                || s.startsWith("register-natives probe=") || s.startsWith("REGISTER-NATIVES") || s.startsWith("k3.a(16777219)")
                || s.startsWith("k3LoadedNative=") || s.startsWith("collectMode=")
                || s.startsWith("dex FAIL") || s.startsWith("loadLibrary FAIL")
                || s.startsWith("MSARM ") || s.startsWith("[ARM]") || s.startsWith("getToken ->")
                || s.startsWith("SETTINGCONFIG ->") || s.startsWith("report(")
                // 护栏三件套（HgIso/HgAbi/HgPairsGate）必须进 applog.txt：现场只拿得到
                // 用户上传的日志文件，logcat 是拿不到的；这三行就是「崩在哪个分支」的答案。
                || s.startsWith("HgIso") || s.startsWith("HgAbi") || s.startsWith("HgPairsGate")
                // branch B 决策/结果行（exp/branchb-only-signer）：子进程被 native 带走后，
                // 主进程只拿得到一份 applog.txt，这两行是「试没试、崩没崩」的唯一回溯。
                || s.startsWith("HgBranchB")
                || s.startsWith("HgSignDeath") || s.startsWith("HgSignVeto")
                || s.startsWith("HgSignSentinel") || s.startsWith("HgSignCrash")
                // 身份拼装日志（com.houg.tv.sign.RealDeviceFields，前缀 HgIdent）：
                // 取流身份是线上排查第一现场，从 metasec 侧经过同一个前缀时也要进 AppLog。
                || s.startsWith("HgIdent")
                // 32 位取流 is_64_* 三参数（fix/is64-params）：这一行是「到底发了什么」的唯一
                // 现场证据，必须进 applog.txt。
                || s.startsWith("HgIs64")
                // UA 对拍日志（同 RealDeviceFields，前缀 HgUa）：UA 与 query 是否同源一眼可见。
                || s.startsWith("HgUa")
                // legacy 兜底成败只认这一行（现场只拿得到 applog.txt，logcat 取不到）
                || s.startsWith("HG_LEGACY")
                // 取流预算/兜底/硬闸汇总（fix/budget-p0）
                || s.startsWith("HG_BUDGET")
                // AP 就绪状态的跨进程落盘（fix/aplist-ready）：子进程写 files/.msdata/ap_ready
                // 的每一次成功/失败都必须能在 applog.txt 里看到，否则「开关为什么走了 builtin」
                // 现场无从还原（主进程只拿得到日志文件，没有 logcat）。
                || s.startsWith("HgApReady");
    }

    /**
     * 预热时序（生产路径）：init 之后立刻把"采集开关 + 业务事件"喂给 native，
     * 让 AP 列表采集尽早开始，而不是等 12s 的慢序列。
     * 打点：行首 [EV] / [READY]。就绪时置 apListReady。
     */
    /**
     * 提前 arming SwitchManager：官方 g3.a() 要等 did/设置就绪后（实测 ~12s）才调
     * SwitchManager.a().b(fetcher, checker)，在此之前所有 sw 查询都因
     * "setupProxy first" 直接返回 false，AP 列表采集也就排到 12s 之后。
     * 这里在 init 之后立刻补一次，让 switch 6/7（采集/场景开关）提前 sync。
     */
    private static void armSwitchManager(final ClassLoader cl) {
        try {
            Class<?> sw = Class.forName("com.bytedance.mobsec.metasec.core.SwitchManager", true, cl);
            Object swi = sw.getMethod("a").invoke(null);
            Object fetcher = appSetFetcher;
            Object checker = appSetChecker;
            if (swi == null || fetcher == null || checker == null) {
                log("[ARM] skip (sw=" + (swi != null) + " fetcher=" + (fetcher != null)
                        + " checker=" + (checker != null) + ")");
                return;
            }
            Class<?> fItf = Class.forName(
                    "com.bytedance.mobsec.metasec.ml.MSConfig$Builder$IFetchAppSettingsByKey", true, cl);
            Class<?> cItf = Class.forName(
                    "com.bytedance.mobsec.metasec.ml.MSConfig$Builder$ICheckAppSettingsUpdated", true, cl);
            sw.getMethod("b", fItf, cItf).invoke(swi, fetcher, checker);
            log("[ARM] SwitchManager.b() invoked @+" + sinceInit() + "ms armed="
                    + sw.getField("c").get(swi));
            // 官方 g3.a() 在 b() 之后立刻调 c(13)：这才是触发 switch 同步/AP 列表采集的开关。
            // 只调 b() 不调 c(13) 时，部分设备 native 永不开始采集（sw: 0 行、h5.a=0、pairs=5）。
            final Object swFinal = swi;
            final Class<?> swCls = sw;
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        Object r = swCls.getMethod("c", int.class).invoke(swFinal, 13);
                        log("[ARM] c(13)=" + r + " @+" + sinceInit() + "ms");
                    } catch (Throwable t) {
                        log("[ARM] c(13) fail " + t);
                    }
                }
            }, "ms-arm-sw13").start();
        } catch (Throwable t) {
            log("[ARM] fail " + t);
        }
    }
    private static void kickEventSequence(final ClassLoader cl) {
        try {
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        Class<?> utils2 = Class.forName(
                                "com.bytedance.mobsec.metasec.ml.MSManagerUtils", true,
                                MetasecSigner.class.getClassLoader());
                        Object m2 = utils2.getMethod("get", String.class).invoke(null, OFFICIAL_APP_ID);
                        if (m2 == null || m2 instanceof Boolean) {
                            log("[EV] no manager, skip");
                            return;
                        }
                        Class<?> mc = m2.getClass();
                        // 1) 先开采集，再喂事件（native 侧先知道 compliance=1 才会走 AP 分支）
                        try {
                            if (COMPLIANCE_MODE != 0) mc.getMethod("setCollectMode", int.class).invoke(m2, collectMode());
                            log("[EV] setCollectMode(" + collectMode() + ") invoked @+"
                                    + sinceInit() + "ms");
                        } catch (Throwable t) {
                            log("[EV] setCollectMode fail " + t);
                        }
                        // 2) 业务事件（不等 3s，压缩到 150ms，官方也只是异步上报）
                        String[][] evs = {
                                {"report", "login"},
                                {"report", "reading"},
                                {"report", "launch"}
                        };
                        for (int i = 0; i < evs.length; i++) {
                            try {
                                mc.getMethod(evs[i][0], String.class).invoke(m2, evs[i][1]);
                                log("[EV] " + evs[i][0] + "(" + evs[i][1] + ") invoked @+"
                                        + sinceInit() + "ms");
                            } catch (Throwable t) {
                                log("[EV] " + evs[i][0] + " fail " + t);
                            }
                            sleepQuiet(150L);
                        }
                        // 3) 拉 token（触发场景查询）+ 队列 flush → native 开始采集 AP
                        try {
                            mc.getMethod("getToken").invoke(m2);
                            log("[EV] getToken(2) invoked @+" + sinceInit() + "ms");
                        } catch (Throwable t) {
                            log("[EV] getToken2 fail " + t);
                        }
                        try {
                            Class<?> q = Class.forName("ms.bd.c.q", true,
                                    MetasecSigner.class.getClassLoader());
                            q.getMethod("b", int.class).invoke(null, 1);
                            log("[EV] q.b(1) invoked @+" + sinceInit() + "ms");
                        } catch (Throwable t) {
                            log("[EV] q.b fail " + t);
                        }
                        // 4) 兜底：再拉一次 token / 事件，直到就绪或 8s 超时
                        for (int i = 0; i < 16 && !apListReady; i++) {
                            sleepQuiet(500L);
                            if (apListReady) break;
                            if (i == 3 || i == 7) {
                                try {
                                    mc.getMethod("getToken").invoke(m2);
                                    log("[EV] getToken(retry" + i + ") @+" + sinceInit() + "ms");
                                } catch (Throwable ignored) { }
                            }
                        }
                        log("[EV] seq done @+" + sinceInit() + "ms ready=" + apListReady);
                    } catch (Throwable t) {
                        log("[EV] seq fail " + t);
                    }
                }
            }, "ms-event-kick").start();
        } catch (Throwable t) {
            log("[EV] setup fail " + t);
        }
    }

    private static long sinceInit() {
        long a = initAnchorMs;
        return a == 0L ? -1L : System.currentTimeMillis() - a;
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    /** 播放前等 AP 采集就绪；返回是否就绪，最多等 maxMs。 */
    public static boolean awaitApListReady(long maxMs) {
        long t0 = System.currentTimeMillis();
        while (!apListReady && System.currentTimeMillis() - t0 < maxMs) {
            sleepQuiet(50L);
        }
        long waited = System.currentTimeMillis() - t0;
        log("[READY] awaitApListReady -> " + apListReady + " waited=" + waited
                + "ms (readyAt=+" + apListReadyElapsed + "ms)");
        return apListReady;
    }

    /** 记一次"还没就绪就签名"的尝试，返回累计次数。 */
    public static int noteSignBeforeReady() {
        return signBeforeReady.incrementAndGet();
    }

    public static int signBeforeReadyCount() {
        return signBeforeReady.get();
    }

    // ------------------------------------------------------------ AP 就绪状态：跨进程发布
    // 问题（2026-12-30）：init/sign 只发生在 :signer 子进程（init() 与 sign() 都被
    // SIGN_IN_SUBPROCESS_ONLY 挡在主进程外），主进程的 apListReady 字段**结构性恒 false**。
    // 于是任何「读 isApListReady() 决定这次要不要用 metasec」的开关（HG_APLIST_BUILTIN_FIRST）
    // 在主进程里都等于永久关掉 metasec —— 为了修 pairs=5 干脆不用 metasec，这不是修，是放弃。
    //
    // 做法：子进程把就绪判定结果落成 files/.msdata/ap_ready，内容一行 "时间戳|值"（如
    // "1751268000000|1"）；主进程只读、不写。为什么是文件而不是 prefs 或 binder：
    //   · SharedPreferences 跨进程不安全（MODE_MULTI_PROCESS 早已废弃），子进程写主进程读会互相踩；
    //   · binder 要 bind :signer，等于在取流预算里插一次可能 2s 的等待，本任务明令不许阻塞；
    //   · 单文件 + 同目录 rename 是原子的：读到的要么是上一版完整内容，要么是这一版完整内容。
    // 失败一律吞掉：状态文件只是观测手段，写不出来最多让主进程继续以为「未就绪」，
    // 绝不能让一次 IO 异常影响签名/取流。

    /** 状态文件目录（相对 filesDir；主/子进程共享同一个 app data 目录）。 */
    private static final String DIR_MSDATA = ".msdata";
    /** 状态文件名。内容 "&lt;写盘毫秒时间戳&gt;|&lt;1=就绪 / 0=未就绪&gt;"。 */
    private static final String F_AP_READY = "ap_ready";
    /**
     * 状态保鲜期：值=1 且写盘时间超过这个窗口没刷新过，一律当无效（按未就绪处理）。
     *
     * <p>为什么必须有时效：子进程被回收、本机后来被停用之后，文件还躺在那里；主进程
     * 若无条件信任，等于拿一份可能几天前的结论决定这次要不要用 metasec。子进程每次
     * 回 MSG_SIGN / MSG_STATE 都顺手刷新时间戳（{@link #AP_READY_REFRESH_MS} 节流），
     * 只要 :signer 还活着就不会过期。
     */
    public static final long AP_READY_FILE_FRESH_MS = 10L * 60_000L;
    /** 子进程刷新节流：60s 内只重写一次，避免 150ms 一次的等 AP 轮询变成写盘风暴。 */
    private static final long AP_READY_REFRESH_MS = 60_000L;
    /** 主进程读盘缓存：500ms 内不重复读（一条取流里 isApListReady 会被连调好几次）。 */
    private static final long AP_READY_READ_CACHE_MS = 500L;
    /** 最近一次读盘结果：0=无效/过期/不存在，1=就绪。 */
    private static volatile int apReadyFileState = 0;
    /** 最近一次读盘时刻（配 {@link #AP_READY_READ_CACHE_MS} 做缓存）。 */
    private static volatile long apReadyFileReadAt = 0L;

    /** 状态文件句柄；取不到 filesDir 时返回 null（整体降级为「没有跨进程观测」）。 */
    private static java.io.File apReadyFile() {
        try {
            Context c = appContextRef;
            if (c == null) {
                try {
                    c = com.houg.tv.App.INSTANCE.getInstance();
                } catch (Throwable ignore) {
                }
            }
            if (c == null) return null;
            return new java.io.File(new java.io.File(c.getFilesDir(), DIR_MSDATA), F_AP_READY);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 子进程侧：把「AP 列表就绪」的当前判定落盘（原子写：临时文件 + rename）。
     *
     * <p>只在 {@code :signer} 里写 —— 主进程里 init/sign 根本不会跑，它写出来的「就绪」
     * 是无源之水，回读等于自证。
     *
     * <p>{@code ready=false} 也照写：子进程刚断言过未就绪，主进程就该看到这个更新的结论，
     * 而不是继续相信十分钟前那份 1。
     *
     * @param ready 当前判定（传 true 时必须与 {@link #apListReady} 一致，本方法会再确认一次）
     * @param why   写盘原因，进日志（init-done / sign / state，方便对时序）
     */
    private static void publishApReady(boolean ready, String why) {
        try {
            if (!inSignerProcess()) return;
            if (ready && !apListReady) return;
            long now = System.currentTimeMillis();
            java.io.File f = apReadyFile();
            if (f == null) return;
            // 节流：同一进程内 60s 一次；但「1 覆盖成 0 / 0 覆盖成 1」这种值变化必须立刻写。
            if (f.exists() && !valueChanged(f, ready) && now - f.lastModified() < AP_READY_REFRESH_MS) {
                return;
            }
            java.io.File dir = f.getParentFile();
            if (dir != null && !dir.exists() && !dir.mkdirs() && !dir.exists()) return;
            byte[] payload = (now + "|" + (ready ? "1" : "0")).getBytes("UTF-8");
            java.io.File tmp = new java.io.File(dir, F_AP_READY + ".tmp");
            java.io.FileOutputStream out = new java.io.FileOutputStream(tmp, false);
            try {
                out.write(payload);
                out.flush();
                try {
                    out.getFD().sync();
                } catch (Throwable ignore) {
                }
            } finally {
                out.close();
            }
            if (!tmp.renameTo(f)) {
                // rename 失败（个别 ROM 的限制）：退化成直接覆写，最坏读到半个值——
                // 解析失败即当未就绪，不会误判成就绪。
                java.io.FileOutputStream out2 = new java.io.FileOutputStream(f, false);
                try {
                    out2.write(payload);
                    out2.flush();
                } finally {
                    out2.close();
                }
                tmp.delete();
            }
            log("HgApReady ready=" + ready + " why=" + why + " ts=" + now);
        } catch (Throwable ignore) {
            // 写不出来不影响主流程：主进程继续读到「未就绪」，行为等价于改动前。
        }
    }

    /** 盘上那份值的「1/0」与本次要写的值不同吗（不同就必须立刻写，跳过节流）。 */
    private static boolean valueChanged(java.io.File f, boolean ready) {
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            try {
                byte[] buf = new byte[64];
                int n = in.read(buf);
                if (n <= 0) return true;
                String s = new String(buf, 0, n, "UTF-8").trim();
                int bar = s.indexOf('|');
                if (bar < 0) return true;
                boolean had = "1".equals(s.substring(bar + 1).trim());
                return had != ready;
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * 子进程侧入口（供 {@code SignerService} 每次回包时调用）：刷新落盘状态的时效。
     *
     * <p>60s 节流，值没变就只更新时间戳；不阻塞、不抛异常。
     */
    public static void refreshApReadyFile(String why) {
        publishApReady(apListReady, why);
    }

    /** 主进程侧：读子进程落盘的状态；1=就绪（且仍在保鲜期内），0=其它一切情况。 */
    private static int readApReadyFile() {
        long now = System.currentTimeMillis();
        if (now - apReadyFileReadAt < AP_READY_READ_CACHE_MS) return apReadyFileState;
        int st = 0;
        try {
            java.io.File f = apReadyFile();
            if (f != null && f.exists() && f.length() > 0 && f.length() <= 128L) {
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                try {
                    byte[] buf = new byte[128];
                    int n = in.read(buf);
                    if (n > 0) {
                        String s = new String(buf, 0, n, "UTF-8").trim();
                        int bar = s.indexOf('|');
                        if (bar > 0 && bar + 1 < s.length()) {
                            long ts = Long.parseLong(s.substring(0, bar).trim());
                            boolean val = "1".equals(s.substring(bar + 1).trim());
                            // 未来时间戳（改过系统时钟）只容忍 60s，避免一个坏值长期生效。
                            if (val && ts > 0L && now - ts <= AP_READY_FILE_FRESH_MS
                                    && ts <= now + 60_000L) {
                                st = 1;
                            }
                        }
                    }
                } finally {
                    in.close();
                }
            }
        } catch (Throwable ignore) {
            st = 0;
        }
        apReadyFileState = st;
        apReadyFileReadAt = now;
        return st;
    }

    /**
     * AP 列表是否就绪。<b>签名不变</b>（调用点一行不用改）：先看本进程字段，为 false 再读
     * {@code files/.msdata/ap_ready}（子进程写，10 分钟保鲜）。
     *
     * <p>:signer 进程里第一条就命中，与改动前逐字节等价；主进程靠第二条才能观测到子进程
     * 里的采集结果 —— 这正是 HG_APLIST_BUILTIN_FIRST 语义正确的前提。
     */
    public static boolean isApListReady() {
        if (apListReady) return true;
        return readApReadyFile() == 1;
    }

    /** 就绪状态的来源：{@code proc}（本进程字段）/ {@code file}（子进程落盘）/ {@code none}。 */
    public static String apListReadySrc() {
        if (apListReady) return "proc";
        return readApReadyFile() == 1 ? "file" : "none";
    }

    public static long apListReadyElapsed() {
        return apListReadyElapsed;
    }
    /** [ARM] 开关门自检：直接读 SwitchManager.d 的 c(armed)/a(fetch)/b(check) 真实状态。 */
    private static void armProbe(ClassLoader cl, String tag) {
        try {
            Class<?> swCls = Class.forName("com.bytedance.mobsec.metasec.core.SwitchManager", true, cl);
            java.lang.reflect.Field fd = swCls.getField("d");
            Object swd = fd.get(null);
            if (swd == null) {
                log("MSARM " + tag + " SwitchManager.d == null (never constructed)");
                return;
            }
            Object armedObj = swCls.getField("c").get(swd);
            boolean armed = ((java.util.concurrent.atomic.AtomicBoolean) armedObj).get();
            Object fa = swCls.getField("a").get(swd);
            Object fb = swCls.getField("b").get(swd);
            log("MSARM " + tag + " SwitchManager.d armed=" + armed + " fetch=" + (fa != null) + " chk=" + (fb != null));
        } catch (Throwable t) {
            log("MSARM " + tag + " introspect fail " + t);
        }
    }

}
