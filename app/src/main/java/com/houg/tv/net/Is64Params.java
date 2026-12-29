package com.houg.tv.net;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.util.Log;

import com.houg.tv.util.AppLog;

import java.util.Map;

/**
 * 32 位取流 query 恢复 {@code is_64_runtime / is_64_device / is_x86_device} 三个 SDK 注入参数。
 *
 * <p>背景（分支 fix/is64-params）：2.1.6.x 起取流 query 故意不带这三个参数，依据是代码里
 * 「纯 32 位设备带 is_64_device=false 被网关判设备能力受限，线上 0 成功」这条注释。
 * 46 份线上云日志复核把这句话推翻了：
 * <ul>
 *   <li>带这三个参数的 22 份里有 5 份出流、合计 46 次成功，其中官方 2.4.1.7 的 VRD-AL10
 *       是 23/23 全成功、官方 2.4.1.5 的 V2302A 是 7/7 全成功；</li>
 *   <li>同一机型 V2302A：官方包 2.4.1.5（带参数）7/7 出流，我方 2.4.1.8(208)（不带参数）
 *       181 次请求 0 成功 —— 这是最强的组内对照；</li>
 *   <li>2.1.6.4(220) 六份日志合计 631 次取流请求 0 成功。</li>
 * </ul>
 *
 * <p>取值口径与官方成功机日志逐字段对齐：
 * <ul>
 *   <li>{@code is_64_runtime} = 进程是否 64 位。22 份带参日志里 32 位进程全部是 false。</li>
 *   <li>{@code is_64_device}  = 设备是否支持 64 位 ABI（{@link AbiExp#deviceSupports64()}）。
 *       官方 VRD-AL10 是「32 位进程 + arm64 设备」，发的是 {@code device=true}（23/23 出流）；
 *       Skyworth 7T863_W55D 仅 armeabi-v7a，发 {@code device=false}（13/15 出流）。
 *       即官方是按设备能力取值，不是按进程位数 —— 见 {@link #DEVICE_BY_CAPABILITY}。</li>
 *   <li>{@code is_x86_device}  = 主 ABI 是否 x86（模拟器 / Intel 平板）。</li>
 * </ul>
 *
 * <p>只改 32 位运行分支：64 位进程没有任何成功样本（2 份 64 位日志 0/103），
 * 按「不确定就只改 32 位分支」保持现状（不发）。
 *
 * <p>开关 {@link #HG_IS64_PARAMS}：false = 一个字都不发，等价改动前行为，用于现场 A/B 对拍。
 */
public final class Is64Params {

    /** 日志 tag：沿用 NetClient，云日志里和 PLAYBACK 行同标签便于串读。 */
    public static final String TAG = "NetClient";

    /** 总开关：默认 true。false = 取流 query 回到改动前（不发 is_64_* 三参数）。 */
    public static final boolean HG_IS64_PARAMS = true;

    /**
     * {@code is_64_device} 取值口径。
     *
     * <p>true（默认）= 设备 64 位能力，与官方成功机日志一致：
     * 官方 2.4.1.7 VRD-AL10（32 位进程 + arm64 设备）发 device=true，23/23 出流；
     * 官方 2.1.2.0 7T863_W55D（仅 armeabi-v7a）发 device=false，13/15 出流。
     *
     * <p>false = 「32 位运行 → 三个参数恒 false」的简化口径（任务书字面写法）。该口径在
     * arm64 设备上会发出线上从未出现过的组合 runtime=false + device=false，所以默认不用；
     * 现场要按字面口径做 A/B 时，改这里重编即可（其余代码不用动）。
     */
    private static final boolean DEVICE_BY_CAPABILITY = true;

    /** 每进程只打一行判读（云日志有行数上限，取流请求每次都在跑，不能刷屏）。 */
    private static volatile boolean sLogged;

    private Is64Params() {
    }

    /**
     * 当前是否「32 位运行」：进程不是 64 位，或实际运行的主 ABI 是 32 位 abi。
     *
     * <p>32 位进程跑在 arm64 设备上时 {@code primaryCpuAbi=armeabi-v7a}，两条判据一致。
     */
    public static boolean in32BitRuntime() {
        if (!AbiExp.is64Process()) return true;
        String abi = primaryCpuAbi();
        return abi != null && !abi.contains("64");
    }

    /**
     * 进程实际运行的主 ABI：{@code ApplicationInfo.primaryCpuAbi} →
     * {@code SUPPORTED_32/64_BIT_ABIS[0]} → {@code SUPPORTED_ABIS[0]}。
     *
     * <p>只用于日志判读（{@code abi=armeabi-v7a}）与 32 位判定，不参与 query 取值。
     */
    public static String primaryCpuAbi() {
        // ApplicationInfo.primaryCpuAbi 是 @hide 字段（公开 SDK 里没有），只能反射读。
        try {
            Context c = appCtx();
            if (c != null) {
                ApplicationInfo ai = c.getApplicationInfo();
                if (ai != null) {
                    java.lang.reflect.Field f = ApplicationInfo.class.getField("primaryCpuAbi");
                    Object v = f.get(ai);
                    if (v instanceof String && !((String) v).trim().isEmpty()) {
                        return ((String) v).trim();
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        try {
            boolean p64 = AbiExp.is64Process();
            String[] abis = p64 ? Build.SUPPORTED_64_BIT_ABIS : Build.SUPPORTED_32_BIT_ABIS;
            if (abis != null && abis.length > 0 && abis[0] != null && !abis[0].isEmpty()) {
                return abis[0];
            }
            abis = Build.SUPPORTED_ABIS;
            if (abis != null && abis.length > 0 && abis[0] != null && !abis[0].isEmpty()) {
                return abis[0];
            }
        } catch (Throwable ignore) {
        }
        return "(unknown)";
    }

    /**
     * 把三个参数写进取流 query 档案（调用点紧跟 {@code host_abi} 之后，与成功机 query 同序）。
     *
     * <p>只在 32 位运行且开关打开时写；已存在的键不覆盖（避免和 [exp/abi-consistency] 变体打架）。
     *
     * @return 是否真的写入了三个参数
     */
    public static boolean apply(Map<String, String> profile) {
        if (profile == null) return false;
        boolean p64 = AbiExp.is64Process();
        boolean p32 = in32BitRuntime();
        boolean x86 = AbiExp.isX86Primary();
        boolean device = DEVICE_BY_CAPABILITY && AbiExp.deviceSupports64();
        boolean send = HG_IS64_PARAMS && p32;
        if (send) {
            putIfAbsent(profile, "is_64_runtime", "false");
            putIfAbsent(profile, "is_64_device", String.valueOf(device));
            putIfAbsent(profile, "is_x86_device", String.valueOf(x86));
        }
        logOnce(p64, p32, device, x86, send);
        return send;
    }

    /** 每次取流前只打一次：进程位数 / 三个参数的取值 / 开关 / 是否真的发了。 */
    private static void logOnce(boolean p64, boolean p32, boolean device, boolean x86, boolean send) {
        if (sLogged) return;
        sLogged = true;
        String line = "HgIs64 runtime=" + p64 + " device=" + device + " x86=" + x86
                + " proc32=" + (p32 ? 1 : 0) + " abi=" + primaryCpuAbi()
                + " sw=" + (HG_IS64_PARAMS ? 1 : 0) + " send=" + (send ? 1 : 0);
        try {
            Log.d(TAG, line);
        } catch (Throwable ignore) {
        }
        try {
            AppLog.INSTANCE.d(TAG, line);
        } catch (Throwable ignore) {
        }
    }

    private static void putIfAbsent(Map<String, String> p, String k, String v) {
        if (v == null) return;
        if (!p.containsKey(k)) p.put(k, v);
    }

    private static Context appCtx() {
        try {
            return com.houg.tv.App.INSTANCE.getInstance();
        } catch (Throwable t) {
            return null;
        }
    }
}
