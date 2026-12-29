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
 *   <li>连续崩 {@link #MAX_DEATHS} 次就落盘停用 metasec，不再反复拉起必崩的子进程；</li>
 *   <li>超时同样按死亡处理（子进程卡在 native 里和崩了没区别，不能拖住首播预算）。</li>
 * </ul>
 */
public final class MetasecIso {

    private static final String TAG = "MetasecPort";
    private static final String PREF = "hg_metasec_guard";
    private static final String K_DEATHS = "signer_deaths";
    /** 连续死亡上限：两次足够区分「偶发」与「必崩」，再拉第三次纯属浪费。 */
    private static final int MAX_DEATHS = 2;
    private static final long BIND_TIMEOUT_MS = 2000L;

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
        // 本机已判死（连续崩过 2 次）：连子进程都不拉起来——拉起来也要再碰一遍会崩的 native。
        if (MetasecSigner.signDisabled()) {
            hg("HG_ISO skip signDisabled stage=" + stage);
            return new Res(null, false, true);
        }
        Bundle data = call(ctx, url, headers, body, timeoutMs, stage);
        if (data == null) return new Res(null, lastApListReady, false);

        lastReady = data.getBoolean(SignerService.K_READY, false);
        lastApListReady = data.getBoolean(SignerService.K_APLIST, false);
        Bundle pairs = data.getBundle(SignerService.K_PAIRS);
        if (!data.getBoolean(SignerService.K_OK, false) || pairs == null) {
            // init 失败 / 签名回 null：子进程还活着，属于结构性不可用，不算崩溃。
            Log.i(TAG, "SIGNER sign 不可用 stage=" + stage
                    + " err=" + data.getString(SignerService.K_ERR));
            // 轮询路径（150ms 一次）节流，别把真现场刷掉
            hgThrottled("unavail-" + stage, "HG_ISO sign unavailable stage=" + stage
                    + " err=" + data.getString(SignerService.K_ERR));
            return new Res(null, lastApListReady, true);
        }
        Map<String, String> m = new HashMap<>();
        for (String k : pairs.keySet()) m.put(k, pairs.getString(k));
        hg("HG_ISO sign ok stage=" + stage + " pairs=" + m.size());
        // 能签出结果说明上次死亡是偶发：清计数，别让历史崩溃累积成永久停用。
        resetDeaths(ctx);
        return new Res(m, lastApListReady, true);
    }

    /** 后台预热：让子进程先跑 init（崩了只是 binder 断，主进程无感），首播时少等一会。 */
    public static void warmup(final Context ctx) {
        if (ctx == null) return;
        if (MetasecSigner.signDisabled()) return;
        final Context app = ctx.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                hg("HG_ISO warmup start");
                Bundle d = call(app, null, null, null, 20000L, "warmup");
                Log.i(TAG, "SIGNER warmup 完成 ready=" + (d != null && d.getBoolean(SignerService.K_READY)));
                hg("HG_ISO warmup done alive=" + (d != null)
                        + " ready=" + (d != null && d.getBoolean(SignerService.K_READY))
                        + " aplist=" + (d != null && d.getBoolean(SignerService.K_APLIST)));
            }
        }, "iso-warmup").start();
    }

    /** 轮询子进程的 AP 列表采集状态，最多等 maxMs。 */
    public static boolean awaitApListReady(Context ctx, long maxMs) {
        if (maxMs <= 0L) return lastApListReady;
        long deadline = System.currentTimeMillis() + maxMs;
        while (System.currentTimeMillis() < deadline) {
            if (lastApListReady) return true;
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

    /**
     * 一次 binder 往返：绑定 :signer → 发 MSG_SIGN（url 为 null 时只 init）→ 收回包 → 解绑。
     * 返回 null 表示子进程死亡/超时（已记账）。
     */
    private static Bundle call(Context ctx, String url, Map<String, String> headers, byte[] body,
                               long timeoutMs, String stage) {
        final AtomicReference<Bundle> reply = new AtomicReference<>();
        final AtomicBoolean dead = new AtomicBoolean(false);
        final CountDownLatch latch = new CountDownLatch(1);
        final long callT0 = System.currentTimeMillis();
        final Messenger replyTo = new Messenger(
                new ReplyHandler(replyHandler().getLooper(), reply));

        ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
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
                    // 身份必须显式带过去：SharedPreferences 在子进程里是「进程启动那一刻」的快照，
                    // 主进程注册完再写盘，子进程读到的仍是空的/旧值，于是绑占位 did、签名头与
                    // URL 里的 did 不一致，网关给 200 空体（2.1.6.3 线上复现的就是这条）。
                    try {
                        if (com.houg.tv.sign.DeviceRegister.registered()) {
                            in.putString(SignerService.K_DID, com.houg.tv.sign.DeviceRegister.deviceId());
                            in.putString(SignerService.K_IID, com.houg.tv.sign.DeviceRegister.installId());
                        }
                    } catch (Throwable ignore) {
                    }
                    req.setData(in);
                    req.replyTo = replyTo;
                    new Messenger(service).send(req);
                } catch (Throwable t) {
                    Log.w(TAG, "SIGNER 发送请求失败 " + t);
                    dead.set(true);
                    latch.countDown();
                }
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                // 子进程死了（native 崩溃最直接的证据）：立刻放行调用方，别等超时。
                dead.set(true);
                latch.countDown();
            }
        };

        boolean bound = false;
        try {
            bound = ctx.bindService(new Intent(ctx, SignerService.class), conn,
                    Context.BIND_AUTO_CREATE);
        } catch (Throwable t) {
            Log.w(TAG, "SIGNER bind 失败 " + t);
        }
        if (!bound) {
            hg("HG_ISO bind FAIL stage=" + stage);
            noteDeath(ctx, stage, "bind-fail");
            return null;
        }
        hgThrottled("bindok-" + stage, "HG_ISO bind ok stage=" + stage
                + " wait=" + Math.max(BIND_TIMEOUT_MS, timeoutMs) + "ms");

        Bundle data = null;
        try {
            long wait = Math.max(BIND_TIMEOUT_MS, timeoutMs);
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
        } finally {
            try {
                ctx.unbindService(conn);
            } catch (Throwable ignore) {
            }
        }
        if (data == null) {
            noteDeath(ctx, stage, dead.get() ? "binder-dead" : "timeout");
        } else {
            hgThrottled("reply-" + stage, "HG_ISO reply stage=" + stage
                    + " cost=" + (System.currentTimeMillis() - callT0) + "ms");
        }
        return data;
    }

    private static void noteDeath(Context ctx, String stage, String why) {
        int n = deaths(ctx) + 1;
        lastReady = false;
        try {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                    .putInt(K_DEATHS, n).commit();
        } catch (Throwable ignore) {
        }
        Log.i(TAG, "SIGNER-DIED stage=" + stage + " why=" + why + " deaths=" + n + "/" + MAX_DEATHS);
        com.houg.tv.util.AppLog.INSTANCE.d(TAG, "SIGNER-DIED stage=" + stage
                + " why=" + why + " deaths=" + n + "/" + MAX_DEATHS);
        hg("HG_ISO " + why + " stage=" + stage + " deaths=" + n + "/" + MAX_DEATHS);
        if (n >= MAX_DEATHS) {
            hg("HG_ISO disableOnThisDevice stage=" + stage + " deaths=" + n + " reason=子进程连续死亡");
            MetasecSigner.disableOnThisDevice(
                    "signer 连续 " + n + " 次死亡（最后 stage=" + stage + "）");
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
