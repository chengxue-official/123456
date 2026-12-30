package com.houg.tv.net;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import com.houg.tv.util.AppLog;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.util.Map;

/**
 * 32 位取流「ABI 一致性」四变体实验开关（实验分支专用，不进正式发版）。
 *
 * <p>背景：线上纯 32 位机（MI PAD，2.1.3.0）取流恒 HTTP 200 + 0 字节，同版本成功机
 * （Skyworth 7T863_W55D）的 query 是 {@code host_abi=armeabi-v7a} 且带
 * {@code is_64_runtime/is_64_device/is_x86_device} 三个 false；而我方代码写死
 * {@code host_abi=arm64-v8a} 且故意不发这三个字段。本类把「到底看哪个字段」做成
 * 运行时可切变体，用同一台设备依次跑 0/1/2/3 定因。
 *
 * <p>开关：应用外部目录 {@code /sdcard/Android/data/com.houg.tv/files/exp.flag}，
 * 内容 0/1/2/3（缺省 0）。进程内只读一次（等价「启动时读」），改值后 force-stop 重启生效。
 *
 * <ul>
 *   <li>0 现状基线：host_abi=arm64-v8a，不发 is_64_*</li>
 *   <li>1 只改 ABI：host_abi 按进程位数推导（32→armeabi-v7a，64→arm64-v8a），不发 is_64_*</li>
 *   <li>2 全一致：host_abi 同上推导 + 发 is_64_runtime/is_64_device/is_x86_device</li>
 *   <li>3 只加参数：host_abi=arm64-v8a + 发三个 is_64_*</li>
 * </ul>
 *
 * <p>判读：每次取流输出一行 {@code HgAbiExp variant=.. host_abi=.. r64=.. d64=.. x86=.. -> http=.. len=..}，
 * {@code len} 为解压后字节数（正常 JSON 远大于 1000，空响应为 0）。
 */
public final class AbiExp {

    public static final String TAG = "HgAbiExp";

    /**
     * [集成] 实验总开关：<b>false = EXP_ABI_* 全部关闭</b>（集成分支与发版默认值）。
     *
     * <p>关闭时 {@link #variant()} 恒 0、不读 exp.flag、不打 HgAbiExp 日志，
     * host_abi 与 is_64_* 的行为与 main 完全一致（arm64-v8a，不发 is_64_*）。
     * 要做 ABI 定因实验必须改这个常量（并打开对应变体常量）后重新编译 ——
     * 装机后写 exp.flag 不会生效，避免现场误开实验影响真实用户。
     */
    public static final boolean EXP_ABI_ENABLED = false;

    /** 变体 1：host_abi 按进程位数推导，不发 is_64_*。 */
    public static final boolean EXP_ABI_V1_HOSTABI = false;

    /** 变体 2：host_abi 按进程位数 + 发三个 is_64_*。 */
    public static final boolean EXP_ABI_V2_IS64 = false;

    /** 变体 3：host_abi 保持 arm64-v8a + 只加三个 is_64_*。 */
    public static final boolean EXP_ABI_V3_IS64_ONLY = false;

    /** 变体是否被允许生效（变体 0 = 基线，永远允许）。 */
    private static boolean variantAllowed(int v) {
        switch (v) {
            case 1:
                return EXP_ABI_V1_HOSTABI;
            case 2:
                return EXP_ABI_V2_IS64;
            case 3:
                return EXP_ABI_V3_IS64_ONLY;
            default:
                return true;
        }
    }

    private static final String FLAG = "exp.flag";
    private static final String FALLBACK_DIR = "/sdcard/Android/data/com.houg.tv/files";
    private static final Object LOCK = new Object();

    /** -1 = 尚未读取；0..3 = 生效变体 */
    private static volatile int sVariant = -1;
    private static volatile Context sCtx;
    private static volatile String sFlagPath = "(unread)";
    private static volatile String sFlagRaw = "";

    private AbiExp() {
    }

    /** 启动时调用一次：读开关并打日志（失败静默，缺省 0）。 */
    public static void warm(Context ctx) {
        try {
            if (ctx != null) sCtx = ctx.getApplicationContext();
        } catch (Throwable ignore) {
        }
        try {
            variant();
        } catch (Throwable ignore) {
        }
    }

    private static Context appCtx() {
        Context c = sCtx;
        if (c != null) return c;
        try {
            return com.houg.tv.App.INSTANCE.getInstance();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 当前生效变体（进程内只解析一次）。 */
    public static int variant() {
        // [集成] 实验总开关关闭 → 恒基线 0，连 exp.flag 都不读（零副作用、零日志）。
        if (!EXP_ABI_ENABLED) {
            return 0;
        }
        int v = sVariant;
        if (v >= 0) return v;
        synchronized (LOCK) {
            if (sVariant >= 0) return sVariant;
            int parsed = 0;
            String path = "(no-ext-dir)";
            String raw = "";
            try {
                Context c = appCtx();
                File dir = c == null ? null : c.getExternalFilesDir(null);
                if (dir == null) dir = new File(FALLBACK_DIR);
                File f = new File(dir, FLAG);
                path = f.getAbsolutePath();
                if (f.isFile()) {
                    BufferedReader r = null;
                    try {
                        r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
                        String line = r.readLine();
                        if (line != null) raw = line.trim();
                    } finally {
                        if (r != null) {
                            try {
                                r.close();
                            } catch (Throwable ignore) {
                            }
                        }
                    }
                    if (raw.length() > 0) {
                        char c0 = raw.charAt(0);
                        if (c0 >= '0' && c0 <= '3') parsed = c0 - '0';
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "read " + FLAG + " failed: " + t);
            }
            sFlagPath = path;
            sFlagRaw = raw;
            // 变体常量没打开的一律回落基线 0（EXP_ABI_* 全 false 时无论 flag 写什么都是 0）。
            parsed = variantAllowed(parsed) ? parsed : 0;
            sVariant = parsed;
            String line = "variant=" + parsed + " flag=" + path + " raw=\"" + raw + "\"";
            Log.i(TAG, line);
            try {
                AppLog.INSTANCE.d(TAG, line);
            } catch (Throwable ignore) {
            }
            return parsed;
        }
    }

    /** 本进程是否 64 位（API 23+ 用 Process.is64Bit()，低版本退回 os.arch）。 */
    public static boolean is64Process() {
        try {
            return android.os.Process.is64Bit();
        } catch (Throwable ignore) {
        }
        try {
            String arch = System.getProperty("os.arch", "");
            return arch.contains("64") || "aarch64".equals(arch);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 设备本身是否支持 64 位 ABI（Build.SUPPORTED_64_BIT_ABIS 非空）。 */
    public static boolean deviceSupports64() {
        try {
            String[] abis = Build.SUPPORTED_64_BIT_ABIS;
            return abis != null && abis.length > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 主 ABI 是否 x86（模拟器/Intel 平板）。 */
    public static boolean isX86Primary() {
        try {
            String[] abis = Build.SUPPORTED_ABIS;
            return abis != null && abis.length > 0 && abis[0] != null && abis[0].startsWith("x86");
        } catch (Throwable t) {
            return false;
        }
    }

    /** 变体 2/3 才发 is_64_* 三个参数。 */
    public static boolean sendsIs64() {
        int v = variant();
        return v == 2 || v == 3;
    }

    /** 取流 query 的 host_abi 值（变体 0/3 恒 arm64-v8a，1/2 按进程位数推导）。 */
    public static String hostAbi() {
        int v = variant();
        if (v == 0 || v == 3) return "arm64-v8a";
        return is64Process() ? "arm64-v8a" : "armeabi-v7a";
    }

    /** 变体 2/3：把三个 is_64_* 按 profile 顺序写进去（紧跟在 host_abi 之后，与成功机 query 同序）。 */
    public static void applyIs64(Map<String, String> profile) {
        if (profile == null) return;
        if (!sendsIs64()) return;
        putIfAbsent(profile, "is_64_runtime", String.valueOf(is64Process()));
        putIfAbsent(profile, "is_64_device", String.valueOf(deviceSupports64()));
        putIfAbsent(profile, "is_x86_device", String.valueOf(isX86Primary()));
    }

    private static void putIfAbsent(Map<String, String> p, String k, String v) {
        if (v == null) return;
        if (!p.containsKey(k)) p.put(k, v);
    }

    /**
     * 每次取流打一行判读日志：变体 / 实际发出的 4 个字段 / HTTP 码 / 解压后长度。
     *
     * @param len    解压后 body 字节数（>1000 即正常 JSON）
     * @param rawLen 解压前字节数（与 len 相同则不打印 raw=）
     */
    public static void logFetch(String url, int http, int len, int rawLen) {
        // [集成] 实验关闭时不产生任何日志（生产包日志零噪音）。
        if (!EXP_ABI_ENABLED) {
            return;
        }
        StringBuilder sb = new StringBuilder(160);
        sb.append("HgAbiExp variant=").append(variant())
                .append(" host_abi=").append(nz(query(url, "host_abi")))
                .append(" r64=").append(nz(query(url, "is_64_runtime")))
                .append(" d64=").append(nz(query(url, "is_64_device")))
                .append(" x86=").append(nz(query(url, "is_x86_device")))
                .append(" -> http=").append(http)
                .append(" len=").append(len);
        if (rawLen != len) sb.append(" raw=").append(rawLen);
        String line = sb.toString();
        Log.i(TAG, line);
        try {
            AppLog.INSTANCE.d("NetClient", line);
        } catch (Throwable ignore) {
        }
    }

    private static String nz(String s) {
        return s == null || s.isEmpty() ? "-" : s;
    }

    /** 从 URL query 里取参数值（不存在返回 null）。 */
    private static String query(String url, String key) {
        if (url == null || key == null) return null;
        int i = url.indexOf('?');
        String q = i >= 0 ? url.substring(i + 1) : url;
        String[] parts = q.split("&");
        for (String p : parts) {
            int eq = p.indexOf('=');
            if (eq <= 0) continue;
            if (p.substring(0, eq).equals(key)) {
                String v = p.substring(eq + 1).trim();
                return v.isEmpty() ? null : v;
            }
        }
        return null;
    }
}
