package com.houg.tv.sign.metasec;

import android.content.Context;
import android.os.Build;

import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 把 metasec 移植出的签名能力接到「真实取流路径」上。
 *
 * <p>为什么需要这一层：{@link MetasecSigner} 只负责「拿 URL + body 换 6 个安全头」，
 * 但官方请求还有一批 TTNet 层加的常规头（UA、X-SS-STUB 等），服务端把它们一起校验。
 * 这一层负责补齐常规头、处理就绪门，并给上层一个「不可用就返回 null」的干净契约，
 * 让 NetClient 能无脑回退到内置签名器。
 *
 * <p>就绪门：AP 列表采集由 native 定时器在 init 后约 17.5s 触发（实测 17.5~17.7s，
 * 提前 arming SwitchManager 压不下去）。采集完成前产出的 Medusa 短 ~20B，服务端
 * 一律回 200 空体，所以签名入口必须等它就绪——等待上限由调用方决定。
 */
public final class MetasecPlayback {

    /** 单次取流最多为「等就绪」付的时间（毫秒）。首播会转圈，但不落空。 */
    public static final long READY_WAIT_MS = 25_000L;

    /**
     * 开关：A/B 实验用。false 时 {@link #sign} 直接返回 null，让上层走自研签名链，
     * 方便在同一台设备、同一身份下对比「metasec 栈」与「自研栈」谁被服务端接受。
     * 由 MainActivity 的 `--ez ms_off true` 启动参数控制。
     */
    public static volatile boolean ENABLED = true;

    private static final String TAG = "MetasecPlayback";

    private MetasecPlayback() {
    }

    /**
     * 初始化（幂等，可在任意线程调用）。
     *
     * @return true 表示 SDK 已就绪（不代表 AP 列表已采集完）
     */
    public static boolean init(Context ctx) {
        if (ctx == null) return MetasecSigner.ready();
        if (MetasecSigner.ready()) return true;
        try {
            return MetasecSigner.init(ctx.getApplicationContext());
        } catch (Throwable t) {
            android.util.Log.e(TAG, "init failed: " + t, t);
            return false;
        }
    }

    /** 是否已完成「可签名」前置条件（SDK 起来了 + AP 列表采集完）。 */
    public static boolean ready() {
        return MetasecSigner.ready() && MetasecSigner.isApListReady();
    }

    /**
     * 用 metasec 给一次取流请求签名。
     *
     * @param url     完整 URL（含 query；本方法的常规头会与它同源）
     * @param gzipBody gzip 后的请求体
     * @return 6 个安全头 + 常规头；不可用/超时返回 null（调用方回退内置签名）
     */
    public static Map<String, String> sign(String url, byte[] gzipBody) {
        if (!ENABLED) return null;
        if (url == null || gzipBody == null) return null;
        if (!MetasecSigner.ready()) return null;

        // 就绪门：没采集完就等，等不到就交回上层（不在这里死等，避免拖垮整条回退链）
        if (!MetasecSigner.isApListReady()) {
            int n = MetasecSigner.noteSignBeforeReady();
            android.util.Log.i(TAG, "wait apList ready (attempt #" + n + ")");
            if (!MetasecSigner.awaitApListReady(READY_WAIT_MS)) {
                android.util.Log.i(TAG, "apList NOT ready after " + READY_WAIT_MS + "ms, fallback");
                return null;
            }
            android.util.Log.i(TAG, "apList ready, signing");
        }

        try {
            Map<String, String> base = baseHeaders(url, gzipBody);
            Map<String, String> sec = MetasecSigner.sign(url, base, gzipBody);
            if (sec == null || sec.isEmpty()) return null;
            // 安全头优先，常规头补齐（同名以安全头为准）
            LinkedHashMap<String, String> out = new LinkedHashMap<>(sec);
            for (Map.Entry<String, String> e : base.entrySet()) {
                if (!out.containsKey(e.getKey())) out.put(e.getKey(), e.getValue());
            }
            return out;
        } catch (Throwable t) {
            android.util.Log.e(TAG, "sign failed: " + t, t);
            return null;
        }
    }

    /**
     * 官方 TTNet 层会加的常规头（不含 6 个安全头）。
     *
     * <p>UA 按本机真实 Build 拼成官方格式：服务端的 device_type/device_brand 取自
     * query，若 UA 里的机型与之对不上，等于自证「不是官方客户端」。
     */
    public static Map<String, String> baseHeaders(String url, byte[] gzipBody) {
        long now = System.currentTimeMillis();
        Map<String, String> h = new LinkedHashMap<>();
        h.put("accept", "application/json; charset=utf-8,application/x-protobuf");
        h.put("accept-encoding", "gzip");
        h.put("content-encoding", "gzip");
        // content-type 必须在【签名之前】就在这里，否则真实播放路径只签 14 项、
        // 之后 NetClient 再 putAll(msRegularHeaders) 才补上 content-type 发出 15 项
        // → 签 14 发 15。bench 路径（msRegularHeaders 先给齐再签）签 15 项就能出流，
        // 日志里 strictPairs=15 全出流、strictPairs=14 全空体，就是这个差异。
        h.put("content-type", "application/json; charset=utf-8");
        h.put("lc", "101");
        h.put("passport-sdk-version", "5051452");
        h.put("sdk-version", "2");
        h.put("user-agent", userAgent());
        h.put("x-reading-request", now + "-" + (long) (Math.random() * 9999999999L));
        h.put("x-ss-req-ticket", String.valueOf(now));
        h.put("x-ss-stub", md5Upper(gzipBody));
        h.put("x-tt-store-region", "cn-hb");
        h.put("x-tt-store-region-src", "did");
        h.put("x-vc-bdturing-sdk-version", "4.0.3.cn");
        h.put("x-xs-from-web", "0");
        return h;
    }

    /** 官方 UA 格式：com.phoenix.read/<vcode> (Linux; U; Android <ver>; zh_CN; <model>; Build/<display>;tt-ok/3.12.13.20) */
    public static String userAgent() {
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        String display = Build.DISPLAY == null ? "" : Build.DISPLAY.trim();
        String rel = Build.VERSION.RELEASE == null ? "" : Build.VERSION.RELEASE;
        return "com.phoenix.read/74732 (Linux; U; Android " + rel + "; zh_CN; "
                + model + "; Build/" + display + ";tt-ok/3.12.13.20)";
    }

    private static String md5Upper(byte[] data) {
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(data);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16))
                        .append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString().toUpperCase();
        } catch (Throwable t) {
            return "";
        }
    }
}
