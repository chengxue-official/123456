package com.houg.tv.sign;

import android.content.res.Resources;
import android.os.Build;
import android.util.DisplayMetrics;

import java.util.Locale;
import java.util.Map;

/**
 * 硬件身份字段的唯一直取真机来源。
 *
 * <p>为什么要有这个类（2026-12-29，docs/qa/32bit/param-mine.md + real-device-fields.md）：
 * 原来 {@link PlaybackSigner#defaultDeviceProfile()} 里的 27 字段画像是一份**假档案模板**
 * （25053RT47C / Redmi / 1280*2772 / dpi 520 / os_api 36），而 v5 取流通道又自己用
 * {@code Build} + {@code DisplayMetrics} 覆写了一遍「真机值」。两套来源混在一起，结果就是：
 * <ul>
 *   <li>取流 query 有时是假档案（自愈档案 flavor=1、诊断 probe、v1 通道），
 *       有时是真机（v5 主通道）——同一台设备两次请求自称两块屏、两个系统版本；</li>
 *   <li>v1 内容接口（{@link SignedRequest}）与注册接口（{@link DeviceRegister}）
 *       从头到尾都报假档案，与 v5 通道报的真机值直接冲突；</li>
 *   <li>线上统计里失败设备普遍出现「机顶盒上报 1280*2772 / dpi=520 / 25053RT47C」，
 *       而 100% 成功的几台一次都没有——假档案是与真机硬件自相矛盾的那一半。</li>
 * </ul>
 *
 * <p>本类的契约：<b>硬件字段永远取真机值，假档案只允许改「渠道 / 版本 / 会话」类字段</b>
 * （channel、aid、app_name、version_code/version_name、pv_player 等，都在
 * {@link PlaybackSigner#defaultDeviceProfile()} 里，本类不碰）。
 *
 * <p>覆盖面：{@link #model()} / {@link #brand()} / {@link #manufacturer()} /
 * {@link #osVersion()} / {@link #osApi()} / {@link #resolution()} / {@link #dpi()} /
 * {@link #romVersion()} 八个取值口，加上 {@link #stamp(Map, String)} 这个「档案盖章」口
 * （只覆盖档案里**已经存在**的键，绝不新增 query 参数，避免改变协议面）。
 *
 * <p>日志：每次拼装身份固定打一行
 * {@code HgIdent src=real|fake|mixed res=<w*h> dpi=<n> os=<api> model=<m> brand=<b>}，
 * 前缀 {@code HgIdent} 已加入 {@code MetasecSigner.critical()} 白名单；写的是
 * {@code AppLog} 的 {@code NetClient} tag，且**不受** {@code NetClient.HG_REQ_SUMMARY}
 * 这类请求摘要开关约束（本类不读任何开关，除下面这一个总开关）。
 *
 * <p>回滚：把 {@link #TRUE_DEVICE_FIELDS_ALWAYS} 改成 {@code false} 重新编译，
 * 全库立刻回到 2026-12-29 之前的行为（假档案可以整体覆写硬件字段）。
 */
public final class RealDeviceFields {

    /**
     * 总开关。true（默认）= 硬件字段恒取真机值，假档案不再覆写；false = 回到旧行为。
     *
     * <p>注意：这是 {@code static final boolean} 常量，javac 会把它内联进调用点，
     * 所以「改开关」必须重新编译（不能靠热更新配置）。选常量而不是 BuildConfig 字段
     * 的原因：本仓库既有的 {@code NetClient.HG_REQ_SUMMARY}、
     * {@code MetasecSigner.SIGN_DISABLED} 都是这个写法，回滚方式保持一致。
     */
    public static final boolean TRUE_DEVICE_FIELDS_ALWAYS = true;

    /** 身份拼装日志前缀；同名前缀已加入 {@code MetasecSigner.critical()} 白名单。 */
    public static final String PREFIX = "HgIdent";

    /** 写 AppLog 用的 tag，与 NetClient.TAG 一致，便于日志页/上报按 NetClient 过滤。 */
    private static final String LOG_TAG = "NetClient";

    // ---------------------------------------------------------------- 假档案旧值
    //
    // 只在 TRUE_DEVICE_FIELDS_ALWAYS=false 时返回；或作为「真机读不到」时的最后兜底
    // （真机上 Build.MODEL 恒非空，这条分支实际只在 JVM 单测/异常环境触发）。
    // 不要在这些常量里加新值——它们的存在只是为了让回滚精确可用。

    private static final String LEGACY_MODEL = "25053RT47C";
    private static final String LEGACY_BRAND = "Redmi";
    private static final String LEGACY_MANUFACTURER = "Xiaomi";
    private static final String LEGACY_OS_VERSION = "16";
    private static final int LEGACY_OS_API = 36;
    private static final String LEGACY_RESOLUTION = "1280*2772";
    private static final int LEGACY_DPI = 520;
    private static final String LEGACY_DENSITY = "xxhdpi";
    private static final String LEGACY_ROM_VERSION = "25053RT47C_16.0.3.0 release-keys";

    /** 屏幕物理像素，缓存一次（"<宽>*<高>" 取 max*min，与既有 v5 通道格式一致）。 */
    private static volatile String resCache;
    /** 屏幕 densityDpi，缓存一次。 */
    private static volatile int dpiCache = -1;
    /** 上一次打过的身份行（去重用，避免内容接口每次请求都刷一行）。 */
    private static volatile String lastLine = "";

    private RealDeviceFields() {
    }

    // ---------------------------------------------------------------- 真机取值口

    /**
     * 设备型号。中文/非 ASCII 型号（如「小明xmM3101智能投影仪」）必须先净化：
     * 直接拼进 query/UA 会让 OkHttp 在发请求前抛 IllegalArgumentException（2.2.9 事故），
     * 上层回退旧路径 → 恒 200 空体。净化规则复用 {@link PlaybackSignerV5#ascii}。
     */
    public static String model() {
        if (!TRUE_DEVICE_FIELDS_ALWAYS) return LEGACY_MODEL;
        return PlaybackSignerV5.ascii(Build.MODEL, LEGACY_MODEL);
    }

    /** 品牌（Build.BRAND）。 */
    public static String brand() {
        if (!TRUE_DEVICE_FIELDS_ALWAYS) return LEGACY_BRAND;
        return PlaybackSignerV5.ascii(Build.BRAND, LEGACY_BRAND);
    }

    /**
     * 厂商（Build.MANUFACTURER）。读不到时退回品牌而不是假的 "Xiaomi"——
     * 宁可自洽地少一个字段，也不再冒用别的机型。
     */
    public static String manufacturer() {
        if (!TRUE_DEVICE_FIELDS_ALWAYS) return LEGACY_MANUFACTURER;
        String m = PlaybackSignerV5.ascii(Build.MANUFACTURER, "");
        return m.isEmpty() ? brand() : m;
    }

    /** 系统版本字符串（Build.VERSION.RELEASE，如 "9" / "13"）。 */
    public static String osVersion() {
        if (!TRUE_DEVICE_FIELDS_ALWAYS) return LEGACY_OS_VERSION;
        return PlaybackSignerV5.ascii(Build.VERSION.RELEASE, LEGACY_OS_VERSION);
    }

    /** 系统 API level，字符串形态（query 参数用）。 */
    public static String osApi() {
        return String.valueOf(osApiInt());
    }

    /** 系统 API level，整数形态（注册 header 里 os_api 是 int）。 */
    public static int osApiInt() {
        if (!TRUE_DEVICE_FIELDS_ALWAYS) return LEGACY_OS_API;
        int api = Build.VERSION.SDK_INT;
        return api > 0 ? api : LEGACY_OS_API;
    }

    /**
     * 物理分辨率 "宽*高"（max*min）。数据源与 v5 主通道完全一致：
     * {@code Resources.getSystem().getDisplayMetrics()}，同一台设备不会出现两种分辨率。
     *
     * <p>读不到时返回 "0*0"：这是「真机未知」的自洽写法，比冒用 1280*2772 更安全——
     * 后者会让服务端把一台机顶盒判成红米手机。
     */
    public static String resolution() {
        if (!TRUE_DEVICE_FIELDS_ALWAYS) return LEGACY_RESOLUTION;
        String c = resCache;
        if (c == null) {
            readMetrics();
            c = resCache;
        }
        return c == null ? "0*0" : c;
    }

    /** 屏幕 densityDpi，字符串形态（query 参数用）。 */
    public static String dpi() {
        return String.valueOf(dpiInt());
    }

    /** 屏幕 densityDpi，整数形态（注册 header 里 density_dpi 是 int）。 */
    public static int dpiInt() {
        if (!TRUE_DEVICE_FIELDS_ALWAYS) return LEGACY_DPI;
        int d = dpiCache;
        if (d < 0) {
            readMetrics();
            d = dpiCache;
        }
        return d > 0 ? d : LEGACY_DPI;
    }

    /**
     * density 分档字符串（注册 header 的 display_density，如 "xhdpi"）。
     * 原来写死 "xxhdpi"——与真机 dpi 一起看就是自相矛盾（dpi=213 的电视报 xxhdpi）。
     */
    public static String densityClass() {
        if (!TRUE_DEVICE_FIELDS_ALWAYS) return LEGACY_DENSITY;
        int d = dpiInt();
        int[] buckets = {120, 160, 213, 240, 320, 480, 640};
        String[] names = {"ldpi", "mdpi", "tvdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi"};
        int best = 1;
        double bestDiff = Double.MAX_VALUE;
        for (int i = 0; i < buckets.length; i++) {
            double diff = Math.abs(Math.log(d / (double) buckets[i]));
            if (diff < bestDiff) {
                bestDiff = diff;
                best = i;
            }
        }
        return names[best];
    }

    /**
     * ROM 版本串：Build.DISPLAY，缺 "release-keys" 后缀时补上
     * （与 v5 主通道 2629-2632 行的既有格式逐字一致）。
     */
    public static String romVersion() {
        if (!TRUE_DEVICE_FIELDS_ALWAYS) return LEGACY_ROM_VERSION;
        String display = Build.DISPLAY == null ? "" : Build.DISPLAY.trim();
        if (display.isEmpty()) return LEGACY_ROM_VERSION;
        return display.toLowerCase(Locale.US).contains("release-keys")
                ? display : display + " release-keys";
    }

    private static void readMetrics() {
        try {
            DisplayMetrics dm = Resources.getSystem().getDisplayMetrics();
            int w = dm.widthPixels;
            int h = dm.heightPixels;
            if (w > 0 && h > 0) {
                resCache = Math.max(w, h) + "*" + Math.min(w, h);
            }
            if (dm.densityDpi > 0) {
                dpiCache = dm.densityDpi;
            }
        } catch (Throwable ignore) {
            // 真机读不到就保持 "0*0" / 旧 dpi 兜底，绝不再退回假档案的 1280*2772。
        }
    }

    // ---------------------------------------------------------------- 档案盖章

    /**
     * 把硬件字段用真机值覆盖到档案里，并打一行 {@code HgIdent} 日志。
     *
     * <p>只覆盖档案里**已经存在**的键（{@link Map#containsKey}）：这些键的集合就是协议面，
     * 本方法绝不新增 query 参数，避免出现「多了一个官方没有的字段」的新风险。
     *
     * @param profile 待发送/待签名的身份档案（可为 null，此时只打日志）
     * @param src     身份来源标签：real / mixed / fake（见 {@link #describe}）
     */
    public static void stamp(Map<String, String> profile, String src) {
        apply(profile);
        log(describe(src, profile));
    }

    /**
     * 同 {@link #stamp}，但只有身份行内容变化时才写日志——用于内容接口
     * （{@link SignedRequest}）这种一次会话要拼几十次身份的高频路径，
     * 避免把 AppLog 200 行环形缓冲刷掉播放失败的现场。
     */
    public static void stampOnce(Map<String, String> profile, String src) {
        apply(profile);
        String line = describe(src, profile);
        if (line.equals(lastLine)) return;
        lastLine = line;
        log(line);
    }

    /** 只打一行身份日志（档案已经在别处按真机值拼好的场合，如 SignedRequest）。 */
    public static void logIdentity(String src) {
        stampOnce(null, src);
    }

    private static void apply(Map<String, String> p) {
        if (p == null || !TRUE_DEVICE_FIELDS_ALWAYS) return;
        putIfPresent(p, "device_type", model());
        putIfPresent(p, "device_model", model());
        putIfPresent(p, "device_brand", brand());
        putIfPresent(p, "device_manufacturer", manufacturer());
        putIfPresent(p, "os_version", osVersion());
        putIfPresent(p, "os_api", osApi());
        putIfPresent(p, "resolution", resolution());
        putIfPresent(p, "dpi", dpi());
        putIfPresent(p, "rom_version", romVersion());
    }

    private static void putIfPresent(Map<String, String> p, String key, String value) {
        if (value == null || value.isEmpty()) return;
        if (p.containsKey(key)) p.put(key, value);
    }

    // ---------------------------------------------------------------- 日志

    /**
     * 身份行（固定格式，勿改字段顺序；日志页/上报脚本按这个前缀与键名抓）：
     * {@code HgIdent src=<real|fake|mixed> res=<w*h> dpi=<n> os=<api> model=<m> brand=<b>}
     *
     * <p>src 语义：
     * <ul>
     *   <li>{@code real} —— 硬件字段全部来自真机，本次没有叠加任何假档案变体；</li>
     *   <li>{@code mixed} —— 硬件字段来自真机，但本次叠加了假档案变体（如取流自愈档案
     *       flavor=1）的渠道/会话类字段；</li>
     *   <li>{@code fake} —— 开关关闭时叠加了假档案变体，硬件字段是假值（仅回滚态出现）。</li>
     * </ul>
     * 取值优先读档案里**实际会发出去**的值，其次读真机值——日志必须反映线上真实请求。
     */
    public static String describe(String src, Map<String, String> p) {
        String res = first(p, resolution(), "resolution");
        String dpi = first(p, dpi(), "dpi");
        String os = first(p, osApi(), "os_api");
        String model = first(p, model(), "device_type", "device_model");
        String brand = first(p, brand(), "device_brand");
        return PREFIX + " src=" + src + " res=" + res + " dpi=" + dpi + " os=" + os
                + " model=" + model + " brand=" + brand;
    }

    private static String first(Map<String, String> p, String def, String... keys) {
        if (p != null) {
            for (String k : keys) {
                String v = p.get(k);
                if (v != null && !v.trim().isEmpty()) return v.trim();
            }
        }
        return def;
    }

    private static void log(String line) {
        try {
            com.houg.tv.util.AppLog.INSTANCE.d(LOG_TAG, line);
        } catch (Throwable ignore) {
            // 日志不可用不能影响取流
        }
    }
}
