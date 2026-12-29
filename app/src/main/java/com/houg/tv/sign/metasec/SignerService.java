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

    public static final String K_URL = "url";
    public static final String K_BODY = "body";
    public static final String K_HEADERS = "headers";
    public static final String K_OK = "ok";
    public static final String K_PAIRS = "pairs";
    public static final String K_READY = "ready";
    public static final String K_APLIST = "aplist";
    public static final String K_ERR = "err";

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
                    reply(msg, MSG_STATE, out);
                }
            }
        };
        messenger = new Messenger(worker);
        Log.i(TAG, "SIGNER-SVC 就绪（独立进程 :signer）");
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
            boolean inited = MetasecSigner.init(getApplicationContext());
            out.putBoolean(K_READY, MetasecSigner.ready());
            out.putBoolean(K_APLIST, MetasecSigner.isApListReady());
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
        reply(msg, MSG_SIGN, out);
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
