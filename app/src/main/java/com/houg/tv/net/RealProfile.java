package com.houg.tv.net;

import android.content.res.Resources;
import android.os.Build;
import android.util.DisplayMetrics;

import com.houg.tv.sign.PlaybackSigner;
import com.houg.tv.sign.PlaybackSignerV5;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 本机真实设备档案：所有真实请求的机型/系统/ABI/分辨率/ROM 取值唯一入口。
 *
 * <p>与 {@link FakeProfile} 的分工：本类只读 {@link Build} / {@link DisplayMetrics}，
 * 不含任何具体机型常量；假档案常量只住在 {@code FakeProfile} 里且默认关闭。
 *
 * <p>为什么要收这一层：历史上 Redmi 25053RT47C 那组值被抄在 12 处，注册、业务签名、
 * 诊断探针、兜底都无条件拿它上报，设备指纹前后不一致，并且污染下游归因
 * （假档案 3893 次请求仅 2 次成功 0.05%，真档案 5874 次 166 次 成功 2.83%）。
 * 之后任何新代码要拿机型，只允许走本类，不许再写具体型号字面量。
 */
public final class RealProfile {

    private RealProfile() {
    }

    /** Build 读不到机型时的中性值：不冒充任何具体机型。 */
    public static final String NEUTRAL_MODEL = "android";

    /** 分辨率取不到时的中性值（电视常用档，不是某个具体机型）。 */
    private static final String NEUTRAL_RESOLUTION = "1920*1080";
    private static final int NEUTRAL_DPI = 240;

    // ------------------------------------------------------------------ 设备字段

    /** 型号：Build.MODEL → Build.DEVICE → 中性值，统一净化成 HTTP 头安全的 ASCII。 */
    public static String model() {
        String v = ascii(Build.MODEL);
        if (!v.isEmpty()) return v;
        v = ascii(Build.DEVICE);
        return v.isEmpty() ? NEUTRAL_MODEL : v;
    }

    /** 品牌：Build.BRAND → 中性值。 */
    public static String brand() {
        String v = ascii(Build.BRAND);
        if (!v.isEmpty()) return v;
        v = ascii(Build.MANUFACTURER);
        return v.isEmpty() ? NEUTRAL_MODEL : v;
    }

    /** 厂商：Build.MANUFACTURER → 品牌推导（与 PlaybackSigner 的 x-medusa 口径一致）。 */
    public static String manufacturer() {
        String v = ascii(Build.MANUFACTURER);
        if (!v.isEmpty()) return v;
        String b = brand();
        String lower = b.toLowerCase(Locale.US);
        if (lower.contains("redmi") || lower.contains("xiaomi")) return "Xiaomi";
        if (lower.contains("samsung")) return "Samsung";
        return b;
    }

    /** 系统版本字符串（Build.VERSION.RELEASE，落空时退回 SDK_INT）。 */
    public static String osVersion() {
        String r = Build.VERSION.RELEASE;
        if (r != null && !r.trim().isEmpty()) return r.trim();
        int sdk = Build.VERSION.SDK_INT;
        return sdk > 0 ? String.valueOf(sdk) : "0";
    }

    /** 系统 API level。 */
    public static int osApi() {
        return Build.VERSION.SDK_INT;
    }

    /** 本机首选 ABI（不伪装成 64 位）。 */
    public static String hostAbi() {
        try {
            String[] abis = Build.SUPPORTED_ABIS;
            if (abis != null && abis.length > 0 && abis[0] != null && !abis[0].isEmpty()) {
                return abis[0];
            }
            if (Build.SUPPORTED_64_BIT_ABIS != null && Build.SUPPORTED_64_BIT_ABIS.length > 0) {
                return "arm64-v8a";
            }
        } catch (Throwable ignore) {
        }
        return "armeabi-v7a";
    }

    /** 是否 64 位运行环境（注册 header 的 custom.host_bit 用它，不再写死 64）。 */
    public static boolean is64Bit() {
        try {
            return Build.SUPPORTED_64_BIT_ABIS != null && Build.SUPPORTED_64_BIT_ABIS.length > 0;
        } catch (Throwable ignore) {
            return false;
        }
    }

    /** 屏幕分辨率 {@code 长*宽}：取本机 DisplayMetrics，落空用中性档。 */
    public static String resolution() {
        try {
            DisplayMetrics dm = Resources.getSystem().getDisplayMetrics();
            int w = dm.widthPixels, h = dm.heightPixels;
            if (w > 0 && h > 0) return Math.max(w, h) + "*" + Math.min(w, h);
        } catch (Throwable ignore) {
        }
        return NEUTRAL_RESOLUTION;
    }

    /** 屏幕密度 dpi：取本机 DisplayMetrics，落空用中性档。 */
    public static int dpi() {
        try {
            int d = Resources.getSystem().getDisplayMetrics().densityDpi;
            if (d > 0) return d;
        } catch (Throwable ignore) {
        }
        return NEUTRAL_DPI;
    }

    /** 构建号（Build.DISPLAY → Build.ID），净化成 ASCII，用于 UA 的 {@code Build/...} 段。 */
    public static String buildId() {
        String v = ascii(Build.DISPLAY);
        if (!v.isEmpty()) return v;
        v = ascii(Build.ID);
        return v;
    }

    /** ROM 版本（HGTV 口径：构建号 + {@code release-keys}）。 */
    public static String romVersion() {
        String display = buildId();
        if (display.isEmpty()) return "release-keys";
        return display.toLowerCase(Locale.US).contains("release-keys")
                ? display : display + " release-keys";
    }

    // ------------------------------------------------------------------ 档案写入

    /**
     * 把本机真实档案写进请求 profile（覆盖内置基线里的机型常量）。
     *
     * <p>覆盖 8 个设备字段：device_type / device_brand / os_version / os_api /
     * host_abi / resolution / dpi / rom_version。
     */
    public static void applyTo(Map<String, String> profile) {
        if (profile == null) return;
        profile.put("device_type", model());
        profile.put("device_brand", brand());
        profile.put("os_version", osVersion());
        profile.put("os_api", String.valueOf(osApi()));
        profile.put("host_abi", hostAbi());
        profile.put("resolution", resolution());
        profile.put("dpi", String.valueOf(dpi()));
        profile.put("rom_version", romVersion());
    }

    /**
     * 真实播放档案：签名基线 + 本机真实设备字段。
     *
     * <p>基线本身是 {@link FakeProfile#signingBaseline()}（签名对拍的固定向量），
     * 它只提供 27 字段的骨架与顺序；机型/系统字段在这里被真实值全覆盖。
     */
    public static LinkedHashMap<String, String> playbackProfile() {
        LinkedHashMap<String, String> p = PlaybackSigner.defaultDeviceProfile();
        applyTo(p);
        return p;
    }

    // ------------------------------------------------------------------ UA

    /** 注册请求 UA（无 Cronet 后缀，与历史 REGISTER_UA 同形）。 */
    public static String registerUa() {
        return "com.phoenix.read/" + PlaybackSigner.versionCodeStr() + " (Linux; U; Android " + osVersion() + "; zh_CN; "
                + model() + "; Build/" + buildId() + ")";
    }

    /** 业务/非播放 UA（无 Cronet 后缀，与历史 APP_UA 同形）。 */
    public static String appUa() {
        return registerUa();
    }

    /** 播放器 UA（带 Cronet/TTNet 后缀，与历史 VIDEO_UA / XGorgon.USER_AGENT 同形）。 */
    public static String videoUa() {
        return "com.phoenix.read/" + PlaybackSigner.versionCodeStr() + " (Linux; U; Android " + osVersion() + "; zh_CN; "
                + model() + "; Build/" + buildId()
                + "; Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08)";
    }

    /** XGorgon 签名链 UA（与 {@link #videoUa()} 同形，单独命名以标注用途）。 */
    public static String gorgonUa() {
        return videoUa();
    }

    // ------------------------------------------------------------------ 内部

    /** 复用 v5 签名的 ASCII 净化（中文机型会让 OkHttp 在发请求前抛异常）。 */
    private static String ascii(String raw) {
        return PlaybackSignerV5.ascii(raw, "");
    }
}
