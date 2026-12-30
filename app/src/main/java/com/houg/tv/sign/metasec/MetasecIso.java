package com.houg.tv.sign.metasec;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.util.Log;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 主进程侧的 metasec 代理：所有 native 签名调用都过 {@link SignerService}（:signer 进程）。
 *
 * <p>线上事故（2.1.6.1(217)）：纯 32 位机型在 metasec 的 native 段 SIGSEGV，主进程直接消失，
 * 用户看到「点播放就闪退」。这里的做法是把崩溃面挪出主进程：
 * <ul>
 *   <li>调用走 binder，子进程崩了主进程只收到 onServiceDisconnected，回 null 后走自研链；</li>
 *   <li>只有拿到原生崩溃证据（G4：标记残留 / ApplicationExitInfo / SIGSEGV 等）才累加死亡数，
 *       第 {@link #MAX_DEATHS} 次才落盘停用——停用标记带 versionCode，升级后自动复位；</li>
 *   <li>主进程进 native 前先同步落盘 risky_pending（G8），主进程真崩了下次启动才有据可依；</li>
 *   <li>纯超时既不记死亡也不立刻熔断：超时可能只是慢机冷启动一次没等到，一票否决会让整段
 *       播放期都掉到自研链（Medusa 652B → 200 空体）。但同一进程连续 {@link #TIMEOUT_VETO_STREAK}
 *       次超时说明原生段确实卡死，此时才熔断，免得每轮都白等 2.5s；</li>
 *   <li>bind-fail 同样不立刻熔断（新装/覆盖安装会瞬时失败），由连续原生证据兜住。</li>
 * </ul>
 */
public final class MetasecIso {

    private static final String TAG = "MetasecPort";
    private static final String PREF = "hg_metasec_guard";
    private static final String K_DEATHS = "signer_deaths";
    /**
     * 连续原生死亡上限：两次足够区分「偶发」与「必崩」，再拉第三次纯属浪费。
     * 注意这里是「原生死亡」——没有原生证据的失败不计数（见 noteDeath 的 G4 注释）。
     */
    private static final int MAX_DEATHS = 2;
    private static final long BIND_TIMEOUT_MS = 2000L;

    /**
     * 原生退避截止毫秒（0 = 未退避）。替代旧的 nativeVeto 永久布尔锁：
     * 一次子进程异常只退避 {@link #VETO_BACKOFF_MS}，到期自动重试原生，不再整会话锁死 builtin。
     */
    private static volatile long nativeVetoUntilMs = 0L;
    private static volatile int vetoCount = 0;
    /** 死亡升级退避截止毫秒（0 = 未升级）：达到死亡阈值后退避 120s 再试，不做永久跳过。 */
    private static volatile long escalatedUntilMs = 0L;
    private static final long VETO_BACKOFF_MS = 45_000L;
    private static final long ESCALATE_BACKOFF_MS = 120_000L;

    private static boolean nativeVetoActive() {
        long u = nativeVetoUntilMs;
        return u > 0L && System.currentTimeMillis() < u;
    }

    private static boolean escalatedActive() {
        long u = escalatedUntilMs;
        return u > 0L && System.currentTimeMillis() < u;
    }

    private static long backoffLeftMs() {
        return Math.max(0L, Math.max(nativeVetoUntilMs, escalatedUntilMs) - System.currentTimeMillis());
    }
    /**
     * 连续超时计数：单次 2.5s 超时可能只是慢机冷启动，不熔断；连续
     * {@link #TIMEOUT_VETO_STREAK} 次说明原生段真卡住，才熔断避免每轮白等。
     */
    private static volatile int timeoutStreak = 0;
    private static final int TIMEOUT_VETO_STREAK = 2;

    /**
     * 「本次容器被纠正」的时钟：>0 表示刚有意请 :signer 退出过。
     *
     * <p>这段窗口里的 binder-dead 是自伤（我们让它退的），不许记进死亡台账：否则修复动作
     * 本身会把本会话退避，之后全部取流掉到 builtin 链（Medusa 652B →
     * 200 空体）—— 修容器反而把设备修成降级，这是必须挡住的自我伤害。
     */
    private static volatile long deliberateResetAt = 0L;
    private static final long DELIBERATE_RESET_WINDOW_MS = 6_000L;

    /** 本进程是否真的 bind 起过 :signer：没拉起过就不必请它退出，下一次 bind 本来就读新快照。 */
    private static volatile boolean signerTouched = false;

    /** 主进程侧打点的节流窗口：aplist-poll（150ms 一次）不能每次都落一行。 */
    private static final long HG_GAP_MS = 30_000L;
    private static final java.util.HashMap<String, Long> hgLast = new java.util.HashMap<>();

    /**
     * 主进程侧关键打点：AppLog + logcat 双写，正文行首统一 "HgSigner " 前缀
     * （与 :signer 子进程里的打点同一套检索键）。
     *
     * <p>为什么要在主进程也记：子进程崩了以后，主进程这边「绑上了没 / 等多久 / binder 死还是超时 /
     * 连续几次后停用」是唯一能解释「为什么这次取流走了自研链」的证据。
     */
    private static void hg(String s) {
        Log.i(TAG, "HgSigner " + s);
        try {
            com.houg.tv.util.AppLog.INSTANCE.d(TAG, "HgSigner " + s);
        } catch (Throwable ignore) {
        }
    }

    /** 同一 key 在 [HG_GAP_MS] 内只落一行（用于 150ms 一次的轮询路径）。 */
    private static void hgThrottled(String key, String s) {
        synchronized (hgLast) {
            long now = System.currentTimeMillis();
            Long last = hgLast.get(key);
            if (last != null && now - last.longValue() < HG_GAP_MS) return;
            hgLast.put(key, Long.valueOf(now));
        }
        hg(s);
    }

    /** 上次子进程回报的状态（供空体兜底判断要不要等 AP 列表重签）。 */
    private static volatile boolean lastApListReady = false;
    private static volatile boolean lastReady = false;

    private MetasecIso() {
    }

    public static final class Res {
        public final Map<String, String> headers;
        public final boolean apListReady;
        public final boolean alive;

        Res(Map<String, String> headers, boolean apListReady, boolean alive) {
            this.headers = headers;
            this.apListReady = apListReady;
            this.alive = alive;
        }

        public boolean signed() {
            return headers != null && !headers.isEmpty();
        }
    }

    public static boolean apListReady() {
        return lastApListReady;
    }

    public static boolean ready() {
        return lastReady;
    }

    private static final class ReplyHandler extends Handler {
        private final AtomicReference<Bundle> out;

        ReplyHandler(android.os.Looper looper, AtomicReference<Bundle> out) {
            super(looper);
            this.out = out;
        }

        @Override
        public void handleMessage(Message msg) {
            synchronized (out) {
                out.set(msg.getData() == null ? new Bundle() : msg.getData());
                out.notifyAll();
            }
        }
    }

    /**
     * binder 回包线程：独立 HandlerThread，不能挂在主线程上——主线程一旦被别的活占住，
     * 回包就排队，取流就会被误判成「子进程卡死」而白走自研链。
     */
    private static Handler replyHandler = null;

    private static synchronized Handler replyHandler() {
        if (replyHandler == null) {
            android.os.HandlerThread t = new android.os.HandlerThread("iso-reply");
            t.setDaemon(true);
            t.start();
            replyHandler = new Handler(t.getLooper());
        }
        return replyHandler;
    }

    /**
     * 在 :signer 进程里 init + sign。绝不抛异常，失败回 null（headers 为空）。
     *
     * @param stage 日志阶段名（v5-sign / v5-aplist / warmup），用于定位崩在哪一步
     */
    public static Res sign(Context ctx, String url, Map<String, String> headers, byte[] body,
                           long timeoutMs, String stage) {
        if (ctx == null || url == null) return new Res(null, lastApListReady, true);
        // 本机已判死（连续崩过 N 次且证据齐全）：连子进程都不拉起来——alive=false 表示当前走不了原生。
        if (MetasecSigner.signDisabled()) {
            hgThrottled("disabled-" + stage, "HG_ISO skip signDisabled stage=" + stage);
            return new Res(null, false, false);
        }
        // 原生退避（有期限，到期自动放行重试）：不再一次异常就把整会话锁死在自研链。
        if (nativeVetoActive() || escalatedActive()) {
            long left = backoffLeftMs();
            Log.i(TAG, "SIGNER 跳过原生 reason=backoff leftMs=" + left + " stage=" + stage);
            hgThrottled("veto-" + stage, "HG_ISO skip sign reason=backoff leftMs=" + left
                    + " escalate=" + escalatedActive() + " count=" + vetoCount + " stage=" + stage);
            // 子进程并未消失（只是本轮主动跳过），alive 不能谎报 true 让上层误判容器健康——
            // alive 的语义统一为「子进程签名链路当前可用」，退避期返回 false。
            return new Res(null, lastApListReady, false);
        }
        if (MetasecSigner.sessionVetoed()) {
            hgThrottled("sveto-" + stage, "HG_ISO skip sign reason=session-veto stage=" + stage);
            return new Res(null, lastApListReady, false);
        }
        // ★ 治容器（docs/qa/32bit/pairs5-rootcause.md §4.2）：native 只认本进程启动那一刻的
        // SharedPreferences 快照，所以「先补齐+校正容器，再 bind」是顺序硬要求。本次若真的
        // 改了容器，先把已在跑的 :signer 请退出——否则 bind 回来的是同一个进程，旧快照继续
        // 生效（getToken() 仍 null、不发 X-Ladon、pairs=5、网关 200 空体）。
        ensureSettingsInstalled(ctx, stage);
        // 硬超时上限 SIGN_SUBPROCESS_TIMEOUT_MS（12s，覆盖 10s 冷启动 init 预算）；
        // 调用方给的预算若不足 2.5s，至少给 2.5s 让冷启动 bind 跑完，不再 1.2s 草草放弃。
        long budget = timeoutMs <= 0L ? MetasecSigner.SIGN_SUBPROCESS_TIMEOUT_MS
                : Math.min(timeoutMs, MetasecSigner.SIGN_SUBPROCESS_TIMEOUT_MS);
        budget = Math.max(2500L, budget);
        signCallT0 = System.currentTimeMillis();
        hgThrottled("signbegin-" + stage, "HG_ISO sign begin stage=" + stage + " budget=" + budget
                + "ms lastReady=" + lastReady + " lastApListReady=" + lastApListReady);
        Bundle data = call(ctx, url, headers, body, budget, stage);
        if (data == null) return new Res(null, lastApListReady, false);

        lastReady = data.getBoolean(SignerService.K_READY, false);
        lastApListReady = data.getBoolean(SignerService.K_APLIST, false);
        Bundle pairs = data.getBundle(SignerService.K_PAIRS);
        if (!data.getBoolean(SignerService.K_OK, false) || pairs == null) {
            // init 失败 / 签名回 null：子进程进程活着，但原生链路本次没产出，alive 记 false。
            hgThrottled("unavail-" + stage, "HG_ISO sign unavailable stage=" + stage
                    + " err=" + data.getString(SignerService.K_ERR)
                    + " cost=" + (System.currentTimeMillis() - callT0Safe()) + "ms");
            return new Res(null, lastApListReady, false);
        }
        Map<String, String> m = new HashMap<>();
        for (String k : pairs.keySet()) m.put(k, pairs.getString(k));
        hg("HG_ISO sign ok stage=" + stage + " pairs=" + m.size());
        // 能签出结果说明上次死亡是偶发：清计数，别让历史崩溃累积成永久停用。
        resetDeaths(ctx);
        timeoutStreak = 0;
        return new Res(m, lastApListReady, true);
    }

    /** 后台预热：让子进程先跑 init（崩了只是 binder 断，主进程无感），首播时少等一会。 */
    public static void warmup(final Context ctx) {
        if (ctx == null) return;
        if (MetasecSigner.signDisabled()) return;
        if (nativeVetoActive() || escalatedActive() || MetasecSigner.sessionVetoed()) return;
        final Context app = ctx.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                hg("HG_ISO warmup start");
                ensureSettingsInstalled(app, "warmup");
                Bundle d = call(app, null, null, null, 20000L, "warmup");
                if (d != null) {
                    lastReady = d.getBoolean(SignerService.K_READY, false);
                    lastApListReady = d.getBoolean(SignerService.K_APLIST, false);
                    if (lastReady) {
                        resetDeaths(app);
                        timeoutStreak = 0;
                    }
                }
                Log.i(TAG, "SIGNER warmup 完成 ready=" + (d != null && d.getBoolean(SignerService.K_READY)));
                hg("HG_ISO warmup done alive=" + (d != null)
                        + " ready=" + (d != null && d.getBoolean(SignerService.K_READY))
                        + " aplist=" + (d != null && d.getBoolean(SignerService.K_APLIST)));
            }
        }, "iso-warmup").start();
    }

    private static long signCallT0 = 0L;
    private static long callT0Safe() {
        return signCallT0;
    }

    /** 轮询子进程的 AP 列表采集状态，最多等 maxMs。 */
    public static boolean awaitApListReady(Context ctx, long maxMs) {
        if (maxMs <= 0L) return lastApListReady;
        long deadline = System.currentTimeMillis() + maxMs;
        while (System.currentTimeMillis() < deadline) {
            if (lastApListReady) return true;
            // 本会话已否决（bind 失败 / 超时 / 原生死亡）：不再拉起子进程白烧 binder，
            // 直接按当前状态返回；调用方看到 false 会走自研链（G4 的否决语义）。
            if (nativeVetoActive() || escalatedActive() || MetasecSigner.sessionVetoed()) {
                hgThrottled("aplist-veto", "HG_ISO aplist poll stop reason=backoff leftMs="
                        + backoffLeftMs());
                return lastApListReady;
            }
            Bundle d = call(ctx, null, null, null, 800L, "aplist-poll");
            if (d != null && d.getBoolean(SignerService.K_APLIST)) return true;
            try {
                Thread.sleep(150L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return lastApListReady;
            }
        }
        return lastApListReady;
    }

    // ==================== 常驻 binder 连接（2.1.7.3） ====================
    // 旧实现每次 call 都 bindService + finally unbindService：Bound-only 服务一旦没有绑定，
    // AMS 立刻销毁并杀死 :signer 进程。后果是每次取流都在冷启动 metasec（~200ms），且
    // 进程死在 k3.a(50331649) 里留下未删的 native marker，被旧哨兵误判为 SIGSEGV 停用。
    // 现在持有常驻 ServiceConnection：只要主进程活着且不退避，:signer 就不会被 AMS 因解绑杀掉。
    private static final Object PERSISTENT_LOCK = new Object();
    private static IBinder persistentBinder = null;
    private static Messenger persistentMessenger = null;
    private static boolean persistentBound = false;
    private static boolean persistentConnecting = false;
    private static boolean persistentDisconnected = false;
    private static ServiceConnection persistentConn = null;

    private static ServiceConnection persistentConnLocked(final Context app) {
        if (persistentConn != null) return persistentConn;
        persistentConn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                synchronized (PERSISTENT_LOCK) {
                    persistentBinder = service;
                    persistentMessenger = new Messenger(service);
                    persistentBound = true;
                    persistentConnecting = false;
                    persistentDisconnected = false;
                    PERSISTENT_LOCK.notifyAll();
                }
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                synchronized (PERSISTENT_LOCK) {
                    persistentBinder = null;
                    persistentMessenger = null;
                    persistentBound = false;
                    persistentConnecting = false;
                    persistentDisconnected = true;
                    PERSISTENT_LOCK.notifyAll();
                }
            }

            @Override
            public void onBindingDied(ComponentName name) {
                onServiceDisconnected(name);
            }

            @Override
            public void onNullBinding(ComponentName name) {
                onServiceDisconnected(name);
            }
        };
        return persistentConn;
    }

    private static Messenger acquireMessenger(Context ctx) {
        Context app = ctx.getApplicationContext();
        synchronized (PERSISTENT_LOCK) {
            Messenger m = persistentMessenger;
            if (m != null && persistentBinder != null && persistentBinder.isBinderAlive()) {
                return m;
            }
        }
        synchronized (PERSISTENT_LOCK) {
            if (persistentMessenger != null && persistentBinder != null
                    && persistentBinder.isBinderAlive()) {
                return persistentMessenger;
            }
            long deadline = System.currentTimeMillis() + BIND_TIMEOUT_MS + 1000L;
            while (System.currentTimeMillis() < deadline) {
                try {
                    if (!persistentConnecting) {
                        persistentConnecting = true;
                        persistentDisconnected = false;
                        ServiceConnection conn = persistentConnLocked(app);
                        boolean ok = app.bindService(
                                new Intent(app, SignerService.class), conn,
                                Context.BIND_AUTO_CREATE);
                        if (!ok) {
                            persistentConnecting = false;
                            persistentBound = false;
                            return null;
                        }
                        persistentBound = true;
                    }
                    while (persistentMessenger == null && !persistentDisconnected
                            && System.currentTimeMillis() < deadline) {
                        long left = deadline - System.currentTimeMillis();
                        PERSISTENT_LOCK.wait(Math.max(50L, Math.min(500L, left)));
                    }
                    if (persistentMessenger != null
                            && (persistentBinder == null || persistentBinder.isBinderAlive())) {
                        return persistentMessenger;
                    }
                    if (persistentDisconnected) {
                        // 上次连接已死：丢掉死引用，下一轮重新 bind。
                        persistentMessenger = null;
                        persistentBinder = null;
                        persistentDisconnected = false;
                        persistentConnecting = false;
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return persistentMessenger;
                } catch (Throwable t) {
                    persistentConnecting = false;
                    return null;
                }
            }
            return persistentMessenger;
        }
    }

    private static void dropPersistentConnection(Context ctx, boolean unbind) {
        Context app = ctx == null ? null : ctx.getApplicationContext();
        ServiceConnection conn = null;
        synchronized (PERSISTENT_LOCK) {
            if (unbind && persistentBound && app != null) {
                conn = persistentConn;
            }
            persistentBinder = null;
            persistentMessenger = null;
            persistentBound = false;
            persistentConnecting = false;
            persistentDisconnected = false;
            if (unbind) {
                persistentConn = null;
            }
            PERSISTENT_LOCK.notifyAll();
        }
        if (conn != null) {
            try {
                app.unbindService(conn);
            } catch (Throwable ignore) {
            }
        }
    }

    /**
     * 一次 binder 往返：复用常驻 :signer 连接发 MSG_SIGN（url 为 null 时只 init）→ 收回包。
     * 不解绑：进程常驻复用，避免每次取流冷 init 和解绑杀进程。
     * 返回 null 表示子进程死亡/超时（已记账）。
     */
    private static Bundle call(Context ctx, String url, Map<String, String> headers, byte[] body,
                               long timeoutMs, String stage) {
        final AtomicReference<Bundle> reply = new AtomicReference<>();
        final AtomicBoolean dead = new AtomicBoolean(false);
        final long callT0 = System.currentTimeMillis();
        final Messenger replyTo = new Messenger(
                new ReplyHandler(replyHandler().getLooper(), reply));

        final boolean risky = MetasecSigner.SIGN_RISKY_PENDING && !"aplist-poll".equals(stage);
        if (risky) MetasecSigner.beginRisky("iso:" + stage, paramOf(url, "vid"));
        boolean completed = false;
        try {
            Messenger svc = acquireMessenger(ctx);
            if (svc == null) {
                hg("HG_ISO bind FAIL stage=" + stage);
                noteDeath(ctx, stage, "bind-fail", callT0);
                return null;
            }
            signerTouched = true;
            hgThrottled("bindok-" + stage, "HG_ISO persistent bind ready stage=" + stage
                    + " wait=" + Math.max(BIND_TIMEOUT_MS, timeoutMs) + "ms");

            try {
                Message req = Message.obtain(null, SignerService.MSG_SIGN);
                Bundle in = new Bundle();
                if (url != null) in.putString(SignerService.K_URL, url);
                if (body != null) in.putByteArray(SignerService.K_BODY, body);
                Bundle hb = new Bundle();
                if (headers != null) {
                    for (Map.Entry<String, String> e : headers.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null) {
                            hb.putString(e.getKey(), e.getValue());
                        }
                    }
                }
                in.putBundle(SignerService.K_HEADERS, hb);
                try {
                    if (com.houg.tv.sign.DeviceRegister.registered()) {
                        in.putString(SignerService.K_DID, com.houg.tv.sign.DeviceRegister.deviceId());
                        in.putString(SignerService.K_IID, com.houg.tv.sign.DeviceRegister.installId());
                    }
                } catch (Throwable ignore) {
                }
                req.setData(in);
                req.replyTo = replyTo;
                svc.send(req);
            } catch (Throwable t) {
                Log.w(TAG, "SIGNER 发送请求失败 " + t);
                dead.set(true);
            }

            Bundle data = null;
            try {
                long wait = url == null ? Math.max(BIND_TIMEOUT_MS, timeoutMs)
                        : Math.max(1200L, timeoutMs);
                long deadline = System.currentTimeMillis() + wait;
                synchronized (reply) {
                    while (reply.get() == null && !dead.get()
                            && System.currentTimeMillis() < deadline) {
                        reply.wait(Math.max(1L, deadline - System.currentTimeMillis()));
                    }
                    data = reply.get();
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            if (data == null) {
                boolean isDead = dead.get() || persistentBinder == null
                        || !persistentBinder.isBinderAlive();
                if (isDead) {
                    // 只清引用，不主动 unbind 活连接；由下次 acquireMessenger 重新拉起。
                    synchronized (PERSISTENT_LOCK) {
                        persistentBinder = null;
                        persistentMessenger = null;
                        persistentBound = false;
                    }
                }
                noteDeath(ctx, stage, isDead ? "binder-dead" : "timeout", callT0);
            } else {
                hgThrottled("reply-" + stage, "HG_ISO reply stage=" + stage
                        + " cost=" + (System.currentTimeMillis() - callT0) + "ms");
                completed = true;
            }
            return data;
        } finally {
            if (risky) MetasecSigner.endRisky(completed);
        }
    }

    /**
     * bind 之前的容器前置动作（顺序硬要求）：补齐+校正 settings 容器；本次真的改写了容器
     * → 请旧 :signer 退出，下一次 bind 才是新快照。
     */
    private static void ensureSettingsInstalled(Context ctx, String stage) {
        boolean repaired = false;
        try {
            repaired = com.houg.tv.sign.metasec.MetasecSettingsInstaller.install(ctx);
        } catch (Throwable t) {
            Log.w(TAG, "SIGNER settings install 失败 " + t);
        }
        boolean resetAsked = false;
        try {
            resetAsked = com.houg.tv.sign.metasec.MetasecSettingsInstaller.consumePendingReset();
        } catch (Throwable ignore) {
        }
        if (!resetAsked && !repaired) return;
        if (!signerTouched) {
            hg("HG_ISO settings repaired stage=" + stage + " staleSigner=none（子进程还没起过）");
            return;
        }
        resetStaleSigner(ctx, stage);
    }

    /**
     * 请还在跑的 :signer 退出（容器刚被纠正，旧 prefs 快照作废）。
     *
     * <p>为什么走 binder 让它自己退、而不是主进程按 pid 杀：本仓现有的进程管理只有这一条
     * 通道（SignerService 的 Messenger），不新增守护/监督机制；pid 复用也伤不到别的进程。
     * 窗口期内本方法置 {@link #deliberateResetAt}，期间观测到的 binder-dead 一律不记死亡
     * （见 {@link #noteDeath}），否则修复动作会把自己退避成 nativeVetoUntilMs。
     */
    private static void resetStaleSigner(Context ctx, String stage) {
        // 先放开我们自己的常驻绑定，否则旧进程会因为我们还持有 bound 引用而不退出。
        dropPersistentConnection(ctx, true);
        deliberateResetAt = System.currentTimeMillis();
        final long t0 = deliberateResetAt;
        final CountDownLatch dead = new CountDownLatch(1);
        ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                try {
                    new Messenger(service).send(Message.obtain(null, SignerService.MSG_RESET));
                } catch (Throwable t) {
                    dead.countDown();
                }
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                dead.countDown();
            }

            @Override
            public void onBindingDied(ComponentName name) {
                dead.countDown();
            }

            @Override
            public void onNullBinding(ComponentName name) {
                dead.countDown();
            }
        };
        boolean bound = false;
        try {
            bound = ctx.bindService(new Intent(ctx, SignerService.class), conn,
                    Context.BIND_AUTO_CREATE);
        } catch (Throwable t) {
            Log.w(TAG, "SIGNER reset bind 失败 " + t);
        }
        if (bound) {
            try {
                dead.await(1500L, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } finally {
                try {
                    ctx.unbindService(conn);
                } catch (Throwable ignore) {
                }
            }
        }
        signerTouched = false;
        hg("HG_ISO settings repaired stage=" + stage + " staleSignerReset="
                + (bound ? "asked" : "skip") + " cost=" + (System.currentTimeMillis() - t0)
                + "ms -> 重新 bind 读新快照");
    }

    /** 从 URL query 里取 vid，纯诊断字段（现场只有 applog，要在日志里认出是哪条取流崩的）。 */
    private static String paramOf(String url, String key) {
        if (url == null || key == null) return "-";
        String p = key + "=";
        int i = url.indexOf(p);
        if (i < 0) return "-";
        int s = i + p.length();
        int e = s;
        while (e < url.length()) {
            char c = url.charAt(e);
            if (c == '&' || c == '#') break;
            e++;
        }
        return e > s ? url.substring(s, e) : "-";
    }

    /**
     * 记录一次「子进程没回来」。
     *
     * <p><b>G4（死亡计数只认原生崩溃证据）</b>：2.1.6.3 起 bind-fail / binder-dead / 纯超时
     * 三者同罪，累计 2 次就 {@link MetasecSigner#disableOnThisDevice} → 落盘
     * sign_disabled=true → 之后所有请求走 builtin 链（只有 5 对签名头）→ 网关静默返回
     * 200 空体。而全新安装、覆盖安装、部分 ROM 拦 bindService 都会出现 bind-fail，
     * 那两次一次 native 都没碰 —— 这是误伤主因之一。
     *
     * <p>现在只有拿到原生崩溃证据才算真死亡：① 子进程进 native 前落盘的标记残留；
     * ② API 30+ 的 ApplicationExitInfo REASON_CRASH_NATIVE；③ SIGSEGV/SIGABRT/signal 11
     * 等致命信号关键字。其余（bind-fail / 纯超时 / 无证据的 binder-dead）只做有期限的
     * 会话退避（20s~45s），到期自动重试，不再永久否决。
     *
     * <p>开关 {@link MetasecSigner#SIGN_DEATH_NATIVE_ONLY}=false 时完全回到旧行为
     * （来者皆计数，bind-fail 连会话熔断都不做）。
     *
     * @param callStartMs 本次 binder 往返开始的时间戳，用于把「这次的退出记录」和
     *                    历史上的崩溃区分开
     */
    private static void noteDeath(Context ctx, String stage, String why, long callStartMs) {
        // 自伤不算死亡：刚才为了刷新 prefs 快照，是我们主动请 :signer 退出的。
        // 不拦这一手，修容器本身就会把本会话退避（后续全部 builtin 链）。
        if ("binder-dead".equals(why) && deliberateResetAt > 0L
                && System.currentTimeMillis() - deliberateResetAt <= DELIBERATE_RESET_WINDOW_MS) {
            lastReady = false;
            hg("HG_ISO " + why + " stage=" + stage + " deliberate=settings-repair（自伤，不记死亡）");
            return;
        }
        // 取证必须放在最前：nativeCrashEvidence 会消费掉标记文件，只能取一次。
        // 只在 binder-dead（进程确实没了）时取证：timeout 时子进程可能还在 native 里跑，
        // 标记在场是正常的，不能当死亡证据。
        String evidence = null;
        if (MetasecSigner.SIGN_DEATH_NATIVE_ONLY && "binder-dead".equals(why)) {
            evidence = MetasecSigner.nativeCrashEvidence(callStartMs);
        }
        boolean nativeDeath = !MetasecSigner.SIGN_DEATH_NATIVE_ONLY || evidence != null;
        lastReady = false;
        // 会话级熔断：只有「这次真的撞到原生」才熔断（=「不足也不许崩」）。
        // 纯超时不熔断：一次 2.5s 等待不该把整段播放期压到 builtin 链（Medusa 652B → 200 空体）；
        // 但同一进程连续 TIMEOUT_VETO_STREAK 次超时说明原生段确实卡住了，这时才熔断，
        // 避免每轮都白等 2.5s 还不干活。bind-fail 同理不熔断，由原生证据兜住。
        boolean subprocessTouched = "binder-dead".equals(why);
        if ("timeout".equals(why)) {
            timeoutStreak++;
            if (timeoutStreak >= TIMEOUT_VETO_STREAK) subprocessTouched = true;
        } else {
            timeoutStreak = 0;
        }
        if (subprocessTouched) {
            nativeVetoUntilMs = System.currentTimeMillis() + VETO_BACKOFF_MS;
            vetoCount++;
        }

        int n = deaths(ctx);
        if (nativeDeath) {
            n = n + 1;
            try {
                ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                        .putInt(K_DEATHS, n).commit();
            } catch (Throwable ignore) {
            }
        }
        String ev = evidence == null ? "-" : evidence;
        Log.i(TAG, "SIGNER-DIED stage=" + stage + " why=" + why + " deaths=" + n + "/" + MAX_DEATHS
                + " nativeDeath=" + nativeDeath + " evidence=" + ev);
        com.houg.tv.util.AppLog.INSTANCE.d(TAG, "SIGNER-DIED stage=" + stage
                + " why=" + why + " deaths=" + n + "/" + MAX_DEATHS
                + " nativeDeath=" + nativeDeath + " evidence=" + ev);
        com.houg.tv.util.AppLog.INSTANCE.d(TAG, "HgSignVeto stage=" + stage
                + " why=" + why + " evidence=" + ev + " backoffMs=" + backoffLeftMs()
                + " count=" + vetoCount + " -> 退避期内走自研链，到期自动重试原生");
        if (nativeDeath && MetasecSigner.SIGN_DEATH_ESCALATE && n >= MetasecSigner.SIGN_DEATH_LIMIT) {
            escalatedUntilMs = System.currentTimeMillis() + ESCALATE_BACKOFF_MS;
            com.houg.tv.util.AppLog.INSTANCE.d(TAG, "HgSignDeath escalate=builtin backoffMs="
                    + ESCALATE_BACKOFF_MS + " deaths=" + n
                    + "/" + MetasecSigner.SIGN_DEATH_LIMIT + " stage=" + stage + " evidence=" + ev);
        }
        hg("HG_ISO " + why + " stage=" + stage + " deaths=" + n + "/" + MAX_DEATHS
                + " nativeDeath=" + nativeDeath + " evidence=" + ev);
        if (nativeDeath && n >= MAX_DEATHS) {
            // 2.1.7.3：永不落盘停用（disableOnThisDevice 内部已改为 30s 临时退避）。
            hg("HG_ISO tempBackOff stage=" + stage + " deaths=" + n
                    + " reason=子进程连续原生死亡 evidence=" + ev);
            MetasecSigner.disableOnThisDevice(
                    "signer 连续 " + n + " 次原生死亡（最后 stage=" + stage + " evidence=" + ev + "）");
            resetDeaths(ctx);
        } else if (nativeDeath && "binder-dead".equals(why)) {
            // 第 1 次「真死亡」只做会话级规避：本进程内不再拉起子进程，死亡数留到下次启动累计。
            // 只对 binder-dead 生效——纯超时可能是子进程在慢机上冷启动，重试往往就好了，
            // 若也一票否决会把整段播放期都压到 builtin 链（Medusa 652B → 200 空体）。
            MetasecSigner.vetoThisSession(
                    "signer death#" + n + "/" + MAX_DEATHS + " stage=" + stage
                            + " why=" + why + " evidence=" + ev, VETO_BACKOFF_MS);
        } else if (!nativeDeath) {
            // 没有原生证据：不记账、不停用；仅退避 20s 让慢 init/冷 binder 喘口气后自动重试。
            MetasecSigner.vetoThisSession("signer no-native-evidence#" + stage + " why=" + why, 20_000L);
        }
    }

    private static void resetDeaths(Context ctx) {
        try {
            if (deaths(ctx) == 0) return;
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                    .remove(K_DEATHS).commit();
        } catch (Throwable ignore) {
        }
    }

    private static int deaths(Context ctx) {
        try {
            return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getInt(K_DEATHS, 0);
        } catch (Throwable t) {
            return 0;
        }
    }
}
