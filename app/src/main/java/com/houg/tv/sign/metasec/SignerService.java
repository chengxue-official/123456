package com.houg.tv.sign.metasec;

import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.util.Log;

import java.util.HashMap;
import java.util.Map;

/**
 * 独立进程（:signer）里的 metasec 签名执行体。
 *
 * <p>为什么必须拆进程：线上日志证实 2.1.6.1(217) 上纯 32 位机型（MI PAD/q201）在
 * metasec 的 native 签名段直接 SIGSEGV —— Java 侧 try/catch 与 UncaughtExceptionHandler
 * 都抓不到，进程一没用户就看到「点播放就闪退」。把 init/sign 关到 :signer 里跑，
 * 崩了只死子进程，主进程收到 binder 死亡后回退自研签名链，界面与播放器完全不受影响。
 *
 * <p>协议：客户端 MetasecIso 每次发一条 MSG_SIGN（url + 常规头 + gzip 体），本服务
 * 在子线程里 init + sign 后原样回 header 键值对；MSG_STATE 只回 ready/apListReady，
 * 供调用方轮询「AP 列表采集完了没」。
 */
public class SignerService extends Service {

    public static final int MSG_SIGN = 1;
    public static final int MSG_STATE = 2;
    /**
     * 主进程改完 settings 容器后要求本进程退出：native 的 SharedPreferences 快照只在进程
     * 启动那一刻读一次，容器改了不换进程等于没改（getToken() 仍 null → 不发 X-Ladon）。
     */
    public static final int MSG_RESET = 3;

    public static final String K_URL = "url";
    public static final String K_BODY = "body";
    public static final String K_HEADERS = "headers";
    public static final String K_OK = "ok";
    public static final String K_PAIRS = "pairs";
    public static final String K_READY = "ready";
    public static final String K_APLIST = "aplist";
    public static final String K_ERR = "err";
    /** 主进程当前身份：子进程的 prefs 缓存看不到主进程后写入的注册结果，必须靠消息带过来。 */
    public static final String K_DID = "did";
    public static final String K_IID = "iid";

    private static final String TAG = "MetasecPort";

    private HandlerThread thread;
    private Handler worker;
    private Messenger messenger;

    @Override
    public void onCreate() {
        super.onCreate();
        // 子进程不写崩溃哨兵 prefs：SharedPreferences 跨进程不安全，记账统一由主进程做。
        MetasecSigner.ISO_MODE = true;
        // 身份落盘在 prefs 里，子进程必须自己 attach 一次，否则 currentDid() 退回占位值，
        // native 头里嵌的 did 与 URL 不符，网关直接给 200 空体。
        try {
            com.houg.tv.sign.DeviceRegister.attach(getApplicationContext());
        } catch (Throwable t) {
            Log.w(TAG, "SIGNER-SVC DeviceRegister.attach 失败 " + t);
        }
        thread = new HandlerThread("iso-signer");
        thread.start();
        worker = new Handler(thread.getLooper()) {
            @Override
            public void handleMessage(Message msg) {
                if (msg.what == MSG_SIGN) {
                    doSign(msg);
                } else if (msg.what == MSG_STATE) {
                    Bundle out = new Bundle();
                    out.putBoolean(K_READY, MetasecSigner.ready());
                    out.putBoolean(K_APLIST, MetasecSigner.isApListReady());
                    out.putBoolean(K_OK, true);
                    // 顺手刷新 files/.msdata/ap_ready 的时间戳（60s 节流、不阻塞）：
                    // 主进程的跨进程观测靠「值 + 时效」，只要本进程活着状态就不该过期。
                    MetasecSigner.refreshApReadyFile("state");
                    reply(msg, MSG_STATE, out);
                } else if (msg.what == MSG_RESET) {
                    doReset();
                }
            }
        };
        messenger = new Messenger(worker);
        Log.i(TAG, "SIGNER-SVC 就绪（独立进程 :signer）");
        appLog("SIGNER-SVC 就绪 pid=" + android.os.Process.myPid());
    }

    @Override
    public IBinder onBind(Intent intent) {
        return messenger == null ? null : messenger.getBinder();
    }

    @Override
    public void onDestroy() {
        try {
            if (thread != null) thread.quitSafely();
        } catch (Throwable ignore) {
        }
        super.onDestroy();
    }

    /**
     * 容器被主进程纠正后主动退出本进程。
     *
     * <p>为什么是「自己退」而不是主进程按 pid 杀：pid 可能被系统复用，杀错目标就是事故；
     * 本进程自杀永远对，且复用本仓既有的进程管理写法（CrashLogger 里同款
     * {@code Process.killProcess(myPid())}），不引入新的守护/监督机制。
     * 退出动作走 SIGKILL 自尽：ApplicationExitInfo 里是 reason=SIGNALED(SIGKILL)，
     * 不含 SIGSEGV/SIGABRT 等原生崩溃关键字，不会被 recoverFromCrash 记成一次原生死亡。
     */
    private void doReset() {
        Log.i(TAG, "SIGNER-SVC reset：settings 容器已改，退出以重读 prefs 快照 pid="
                + android.os.Process.myPid());
        appLog("SIGNER-RESET 退出重读 prefs 快照 pid=" + android.os.Process.myPid());
        try {
            android.os.Process.killProcess(android.os.Process.myPid());
        } catch (Throwable t) {
            Log.w(TAG, "SIGNER-SVC reset killProcess 失败，退回 System.exit " + t);
        }
        System.exit(0);
    }

    private void doSign(Message msg) {
        Bundle in = msg.getData();
        Bundle out = new Bundle();
        long t0 = System.currentTimeMillis();
        try {
            String url = in == null ? null : in.getString(K_URL);
            byte[] body = in == null ? null : in.getByteArray(K_BODY);
            HashMap<String, String> headers = new HashMap<>();
            Bundle hb = in == null ? null : in.getBundle(K_HEADERS);
            if (hb != null) {
                for (String k : hb.keySet()) headers.put(k, hb.getString(k));
            }
            // 主进程透传的身份优先：本进程 prefs 镜像可能还停在上次启动的状态。
            String pushDid = in == null ? null : in.getString(K_DID);
            String pushIid = in == null ? null : in.getString(K_IID);
            if (pushDid != null && !pushDid.trim().isEmpty()) {
                MetasecSigner.INJECT_DID = pushDid.trim();
            } else {
                MetasecSigner.INJECT_DID = null;
            }
            if (pushIid != null && !pushIid.trim().isEmpty()) {
                MetasecSigner.INJECT_IID = pushIid.trim();
            } else {
                MetasecSigner.INJECT_IID = null;
            }
            boolean inited = MetasecSigner.init(getApplicationContext());
            logIdentity(url);
            out.putBoolean(K_READY, MetasecSigner.ready());
            out.putBoolean(K_APLIST, MetasecSigner.isApListReady());
            // init 成功那一刻 MetasecSigner 已强制写过一次 ap_ready；这里补一次带节流的刷新，
            // 覆盖「本次 init 失败 / 尚未就绪」的结论，也把时间戳顶到最近一次 binder 往返。
            MetasecSigner.refreshApReadyFile("sign");
            if (url == null) {
                // 预热/轮询：只跑 init，不签名。
                out.putBoolean(K_OK, false);
                out.putString(K_ERR, "init-only");
            } else if (!inited || !MetasecSigner.ready()) {
                out.putBoolean(K_OK, false);
                out.putString(K_ERR, "init-fail:" + MetasecSigner.initError());
            } else {
                Map<String, String> r = MetasecSigner.sign(url, headers, body);
                if (r == null || r.isEmpty()) {
                    out.putBoolean(K_OK, false);
                    out.putString(K_ERR, "sign-null");
                } else {
                    Bundle pairs = new Bundle();
                    for (Map.Entry<String, String> e : r.entrySet()) {
                        pairs.putString(e.getKey(), e.getValue());
                    }
                    out.putBundle(K_PAIRS, pairs);
                    out.putBoolean(K_OK, true);
                }
                out.putBoolean(K_APLIST, MetasecSigner.isApListReady());
            }
        } catch (Throwable t) {
            out.putBoolean(K_OK, false);
            out.putString(K_ERR, t.getClass().getSimpleName() + ":" + t.getMessage());
        }
        Log.i(TAG, "SIGNER-SVC sign ok=" + out.getBoolean(K_OK)
                + " pairs=" + (out.getBundle(K_PAIRS) == null ? 0 : out.getBundle(K_PAIRS).size())
                + " cost=" + (System.currentTimeMillis() - t0) + "ms"
                + (out.getBoolean(K_OK) ? "" : " err=" + out.getString(K_ERR)));
        long now = System.currentTimeMillis();
        if (!out.getBoolean(K_OK)) {
            String err = out.getString(K_ERR, "?");
            synchronized (SignerService.class) {
                if (!err.equals(lastFailErr) || now - lastFailLogAt >= 10_000L) {
                    lastFailErr = err;
                    lastFailLogAt = now;
                    appLog("SIGNER-SVC sign ok=false err=" + err
                            + " cost=" + (System.currentTimeMillis() - t0) + "ms"
                            + " urlNull=" + (msg.getData() == null
                                    || msg.getData().getString(K_URL) == null));
                }
            }
        } else if (now - lastOkLogAt >= 60_000L) {
            lastOkLogAt = now;
            appLog("SIGNER-SVC sign ok=true pairs=" + out.getBundle(K_PAIRS).size()
                    + " cost=" + (System.currentTimeMillis() - t0) + "ms"
                    + " aplist=" + out.getBoolean(K_APLIST));
        }
        reply(msg, MSG_SIGN, out);
    }

    private static volatile long lastOkLogAt = 0L;
    private static volatile long lastFailLogAt = 0L;
    private static volatile String lastFailErr = "";

    private static void appLog(String s) {
        try {
            com.houg.tv.util.AppLog.INSTANCE.signer(s);
        } catch (Throwable ignore) {
        }
    }

    /**
     * 把「子进程实际绑定的身份」和「URL 里携带的身份」并排打出来。
     *
     * <p>为什么要专门记这一条：v5 取流网关按 did 校验签名头，两边不一致时返回 200 空体，
     * 客户端只看到「接口未返回有效数据」，现场无法区分是签名坏了还是身份错了。
     */
    private void logIdentity(String url) {
        String did = "?", iid = "?", boundDid = "?", boundIid = "?";
        boolean reg = false;
        try {
            reg = com.houg.tv.sign.DeviceRegister.registered();
            did = com.houg.tv.sign.DeviceRegister.deviceId();
            iid = com.houg.tv.sign.DeviceRegister.installId();
            boundDid = MetasecSigner.boundDid();
            boundIid = MetasecSigner.boundIid();
        } catch (Throwable ignore) {
        }
        Log.i(TAG, "SIGNER-SVC identity reg=" + reg
                + " did=" + did + " iid=" + iid
                + " boundDid=" + boundDid + " boundIid=" + boundIid
                + " urlDid=" + param(url, "device_id") + " urlIid=" + param(url, "iid"));
    }

    private static String param(String url, String key) {
        if (url == null) return "-";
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

    private void reply(Message msg, int what, Bundle data) {
        if (msg.replyTo == null) return;
        Message back = Message.obtain(null, what);
        back.setData(data);
        try {
            msg.replyTo.send(back);
        } catch (Throwable t) {
            Log.w(TAG, "SIGNER-SVC reply 失败 " + t);
        }
    }
}
