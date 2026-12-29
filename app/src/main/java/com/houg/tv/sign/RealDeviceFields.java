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

    /**
     * 系统版本字符串（Build.VERSION.RELEASE，如 "9" / "13"）。
     *
     * <p>2026-12-29：RELEASE 读不到 / 是占位符 "REL" 时退回 {@link Build.VERSION#SDK_INT}
     * 的数字串（老机型 API≤27 的定制 ROM 常见），而不是冒充 Android 16——系统版本既要进
     * query 也要进 UA，两端必须同源（见下面 UA 段）。
     */
    public static String osVersion() {
        if (!TRUE_DEVICE_FIELDS_ALWAYS) return LEGACY_OS_VERSION;
        String rel = PlaybackSignerV5.ascii(Build.VERSION.RELEASE, "");
        if (!rel.isEmpty() && !"REL".equalsIgnoreCase(rel) && !"UNKNOWN".equalsIgnoreCase(rel)) {
            return rel;
        }
        int api = Build.VERSION.SDK_INT;
        return api > 0 ? String.valueOf(api) : LEGACY_OS_VERSION;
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

    // ---------------------------------------------------------------- UA 同源（2026-12-29）
    //
    // 为什么要有这一段（报告：docs/qa/32bit/ua-consistency.md）：
    // 改动前同一台手机发出的请求自称两套身份——query 里的机型/系统/ROM 走的是本类的真机值
    // （0330ef2 已统一），而所有自拼的 User-Agent 恒为
    //   "com.phoenix.read/74732 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3…)"
    // 即：写死的红米机型 + Android 16 + 假 ROM 串，与真机（如 B460A / Android 11 / 真机
    // Build.DISPLAY）直接冲突；宿主版本段还写死 74732，与注入的 metasec 世代（32 位
    // 74932）也可能不一致。取流回 200 + 0 字节正是「身份被判不一致」的典型外观，
    // UA 与 query 必须同源，否则等于自己举报自己。
    //
    // 做法：UA 只由本类的真机取值口拼装——机型 {@link #model()}、系统 {@link #osVersion()}、
    // ROM 段 {@link #buildSegment()}（与 {@link #romVersion()} 同一个 Build.DISPLAY 源）、
    // 宿主版本段 BuildConfig.METASEC_VC（与 query 的 version_code 同源）。UA 形态
    // （包名/版本段、zh_CN、Cronet / tt-ok 后缀）逐字保留：只换「取值来源」，
    // 不改变任何签名输入的拼法。
    //
    // PlaybackSigner / PlaybackSignerV5 保持不动：它们仍是 JDK 纯逻辑（回归用 javac 就能跑），
    // 其内部 UA 常量只作「开关关闭时」的逐字回滚值；实际上网的头由下面的方法给出
    // （v1 通道在 NetClient.playbackPost 里覆盖同一条头，只替换取值来源）。

    /**
     * UA 一致性开关。true（默认）= UA 的机型/系统/ROM/版本段全部取真机 + BuildConfig；
     * false = 逐字回到改动前的常量（{@code PlaybackSigner.VIDEO_UA/APP_UA}、
     * {@code DeviceRegister.REGISTER_UA}、{@code PlaybackSignerV5.ua(defaultProfile())}），
     * 供实机 A/B 对拍。与 {@link #TRUE_DEVICE_FIELDS_ALWAYS} 同一写法：{@code static final}
     * 会被 javac 内联，改开关必须重编，热更新改不了。
     */
    public static final boolean UA_CONSISTENT = true;

    /** v1 取流 UA 的 Cronet 段（4.6 世代）。网络栈版本标识不是设备身份，不跟随真机。 */
    private static final String UA_CRONET_V1 =
            "Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08";

    /** v5 档案通道 UA 的 Cronet 段（8d40f833 世代）。 */
    private static final String UA_CRONET_V5 =
            "Cronet/TTNetVersion:8d40f833 2026-03-03 QuicVersion:21ac1950 2025-11-18";

    /** Build/ 段兜底：旧 UA 常量里的 Redmi 指纹串（真机读得到 Build.DISPLAY 时用不到）。 */
    private static final String LEGACY_BUILD_DISPLAY = "BP2A.250605.031.A3";

    /** UA 日志前缀；已加入 {@code MetasecSigner.critical()} 白名单。 */
    public static final String UA_PREFIX = "HgUa";

    /** 上一行 UA 日志（去重：内容接口一次会话要拼几十条 UA，别把 AppLog 刷掉失败现场）。 */
    private static volatile String lastUaLine = "";

    /** 宿主 app 段：包名/版本号（版本号跟注入的 metasec 世代，与 query 的 version_code 同源）。 */
    private static String appSegment() {
        return "com.phoenix.read/" + com.houg.tv.BuildConfig.METASEC_VC;
    }

    /**
     * UA 的 Build/ 段：Build.DISPLAY，去掉 "release-keys" 后缀
     * （历史 UA 形态里不带该后缀；query 的 rom_version 才带，两者语义不同）。
     */
    private static String buildSegment() {
        if (!TRUE_DEVICE_FIELDS_ALWAYS) return LEGACY_BUILD_DISPLAY;
        String d = PlaybackSignerV5.ascii(Build.DISPLAY, LEGACY_BUILD_DISPLAY);
        int cut = d.toLowerCase(Locale.US).indexOf(" release-keys");
        return cut > 0 ? d.substring(0, cut) : d;
    }

    /** UA 公共前缀（不含结尾括号）：{@code com.phoenix.read/<vc> (Linux; U; Android <os>; <lang>; <model>; Build/<rom>}。 */
    private static String uaBase(String lang) {
        return appSegment() + " (Linux; U; Android " + osVersion() + "; " + lang + "; " + model()
                + "; Build/" + buildSegment();
    }

    /**
     * 无 Cronet 段的 App UA：设备注册头、域名查询、普通接口的自拼头用。
     * 形态与改动前的 {@link PlaybackSigner#APP_UA} / REGISTER_UA 逐字一致，只把
     * 25053RT47C / Android 16 / Build/BP2A… 换成真机值。
     */
    public static String appUa() {
        return logUa("app", UA_CONSISTENT ? uaBase("zh_CN") + ")" : PlaybackSigner.APP_UA);
    }

    /** v1 取流 UA（带 Cronet 段）：播放 POST、fallback 播放地址 GET、内容接口头用。 */
    public static String videoUa() {
        return logUa("video", UA_CONSISTENT
                ? uaBase("zh_CN") + "; " + UA_CRONET_V1 + ")"
                : PlaybackSigner.VIDEO_UA);
    }

    /** v5 档案通道 UA（Cronet 8d40f833 世代）：云收藏 / 云历史 / 账号等 GET 用。 */
    public static String uaV5() {
        return logUa("v5", UA_CONSISTENT
                ? uaBase("zh_CN") + "; " + UA_CRONET_V5 + ")"
                : PlaybackSignerV5.ua(PlaybackSigner.defaultDeviceProfile()));
    }

    /**
     * metasec 官方签名链的常规头 UA（{@code zh_CN_#Hans} + {@code tt-ok/} 世代）。
     *
     * <p><b>这条 UA 是官方 metasec 签名输入</b>（NetClient 把整份常规头喂给
     * MetasecSigner → k3.a，arrStrict 含全部非安全头键值对），所以只统一「取值来源」：
     * 机型/系统/ROM 段与 query 逐字同源，格式、语言段与 {@code ;tt-ok/3.12.13.20} 后缀
     * 一个字符不动。老代码的兜底是 "V2245A"/"V417IR"（vivo 另一台机），与 query 的兜底
     * （本类 LEGACY_MODEL）自相矛盾，这里一并收口。
     */
    public static String metasecUa() {
        if (!UA_CONSISTENT) {
            return logUa("metasec",
                    "com.phoenix.read/" + com.houg.tv.BuildConfig.METASEC_VC + " (Linux; U; Android "
                            + PlaybackSignerV5.ascii(Build.VERSION.RELEASE, "16")
                            + "; zh_CN_#Hans; " + PlaybackSignerV5.ascii(Build.MODEL, "V2245A")
                            + "; Build/" + PlaybackSignerV5.ascii(Build.DISPLAY, "V417IR")
                            + ";tt-ok/3.12.13.20)");
        }
        return logUa("metasec", uaBase("zh_CN_#Hans") + ";tt-ok/3.12.13.20)");
    }

    /**
     * UA 对拍日志（固定格式，勿改字段顺序；QA 脚本按前缀 + 键名抓）：
     * {@code HgUa ua=<前80字符> model=<Build.MODEL> os=<Build.VERSION.RELEASE> dpi=<densityDpi> variant=<app|video|v5|metasec>}
     *
     * <p>只在内容变化时写一行：同一台设备上 app/video/v5/metasec 各一行；
     * 同在 {@code NetClient} tag 下、不受请求摘要开关约束，方便和 {@code HgIdent} 行对齐看。
     */
    private static String logUa(String variant, String ua) {
        try {
            String line = UA_PREFIX
                    + " ua=" + head(ua, 80)
                    + " model=" + Build.MODEL
                    + " os=" + Build.VERSION.RELEASE
                    + " dpi=" + dpiInt()
                    + " variant=" + variant;
            if (!line.equals(lastUaLine)) {
                lastUaLine = line;
                log(line);
            }
        } catch (Throwable ignore) {
            // 日志不可用不能影响取流
        }
        return ua;
    }

    private static String head(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n);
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
