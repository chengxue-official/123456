package com.houg.tv.sign;

import android.content.res.Resources;
import android.os.Build;
import android.util.DisplayMetrics;

import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 同进程内唯一的设备画像（single source of truth）。
 *
 * <p>修复前的实测矛盾（同一个 device_id、同一进程、同一次运行）：
 * <ul>
 *   <li>取流 video_model：version_code=74932 / device_type=本机 Build.MODEL / os_api=本机 SDK /
 *       channel=69310258a；</li>
 *   <li>搜索·首页·详情·评论：version_code=74732 / device_type=25053RT47C / os_api=36 /
 *       channel=update_64（全部硬编码常量，见 {@link SignedRequest}）。</li>
 * </ul>
 * 网关一旦做指纹一致性校验，同一设备两套画像就会被判成不可信（与取流概率性 200 空体吻合）。
 *
 * <p>统一口径=「取流那套」：
 * <ul>
 *   <li>版本类字段一律取 {@code BuildConfig.METASEC_VC/METASEC_VN}（gradle 按 abiTarget 生成：
 *       32 位 74932/7.4.9.32，64 位 74732/7.4.7.32），且必须与注入的 libmetasec_ml.so 内部版本一致，
 *       否则签名栈与 query 自相矛盾；</li>
 *   <li>机型类字段一律取本机真实 {@link Build}（型号/品牌/系统版本/API/分辨率/dpi/ROM）；</li>
 *   <li>channel 取 {@link #CHANNEL}，与 {@link DeviceRegister} 创建 device_id 时声明的那个一致
 *       （内容接口原来的 update_64 与身份来源不符）。</li>
 * </ul>
 *
 * <p>{@link #UNIFY_PROFILE} 关掉即各调用点恢复旧的硬编码行为，便于线上快速回滚。
 */
public final class DeviceProfile {

    /** 总开关：true=全接口统一画像；false=各接口恢复旧行为（旧值仍留在各调用点的 else 分支里）。 */
    public static final boolean UNIFY_PROFILE = true;

    /**
     * 统一 channel。69310258a = {@link DeviceRegister} 注册 header 里声明的渠道（device_id 的来源），
     * 也是 32 位取流 query 的原值；内容接口原用 update_64（64 位升级包渠道），与注册来源矛盾。
     */
    public static final String CHANNEL = "69310258a";

    /**
     * host_abi 恒为 arm64-v8a：线上纯 32 位电视日志证明 armeabi-v7a 全空体，
     * 已证明与失败无关，本次不动（见 NetClient.playbackPostV5 注释）。
     */
    public static final String HOST_ABI = "arm64-v8a";

    private static final String TAG = "HgProfile";
    private static final Set<String> LOGGED = new HashSet<>();

    private static volatile DeviceProfile INSTANCE;

    public final int versionCode;
    public final String versionName;
    public final String channel;
    public final String deviceType;
    public final String deviceBrand;
    public final String deviceManufacturer;
    public final String osVersion;
    public final String osApi;
    public final String resolution;
    public final String dpi;
    public final String romVersion;
    /** 本机 Build.DISPLAY 的安全形态（UA 用）。 */
    public final String buildDisplay;

    private DeviceProfile() {
        this.versionCode = com.houg.tv.BuildConfig.METASEC_VC;
        this.versionName = com.houg.tv.BuildConfig.METASEC_VN;
        this.channel = CHANNEL;
        // 型号/品牌可能是中文（投影仪等）→ 必须净化成 ASCII，否则 UA 里出现非 ASCII，
        // OkHttp 在请求发出前就抛 IllegalArgumentException（线上 2.2.9 事故）。
        this.deviceType = PlaybackSignerV5.ascii(Build.MODEL, "25053RT47C");
        this.deviceBrand = PlaybackSignerV5.ascii(Build.BRAND, "Redmi");
        this.deviceManufacturer = PlaybackSignerV5.ascii(Build.MANUFACTURER, "Xiaomi");
        this.osVersion = PlaybackSignerV5.ascii(Build.VERSION.RELEASE, "16");
        this.osApi = String.valueOf(Build.VERSION.SDK_INT);
        this.buildDisplay = PlaybackSignerV5.ascii(Build.DISPLAY, "BP2A.250605.031.A3");

        String resValue = "1280*2772";
        String dpiValue = "520";
        try {
            DisplayMetrics dm = Resources.getSystem().getDisplayMetrics();
            int w = dm.widthPixels, h = dm.heightPixels;
            if (w > 0 && h > 0) resValue = Math.max(w, h) + "*" + Math.min(w, h);
            if (dm.densityDpi > 0) dpiValue = String.valueOf(dm.densityDpi);
        } catch (Throwable ignore) {
            // 早期进程/无显示设备：退回主库默认值，保持字段存在（缺字段同样会被网关判不完整）。
        }
        this.resolution = resValue;
        this.dpi = dpiValue;
        this.romVersion = buildDisplay.toLowerCase(Locale.US).contains("release-keys")
                ? buildDisplay : buildDisplay + " release-keys";

        // 纯 JDK 的签名栈（PlaybackSigner）不引 android，UA 由这里注入，避免自研回退路径的
        // UA 里还残留 74732/25053RT47C。
        PlaybackSigner.bindUa(userAgentCronet(), userAgentSimple());
    }

    public static boolean on() {
        return UNIFY_PROFILE;
    }

    public static DeviceProfile get() {
        DeviceProfile p = INSTANCE;
        if (p == null) {
            synchronized (DeviceProfile.class) {
                p = INSTANCE;
                if (p == null) {
                    p = new DeviceProfile();
                    INSTANCE = p;
                }
            }
        }
        return p;
    }

    /** CPU 位数标签（4 = 32 位进程，8 = 64 位进程）；只用于诊断输出。 */
    public static int processBits() {
        return (android.os.Process.is64Bit() ? 8 : 4);
    }

    /**
     * 带 Cronet 尾巴的 UA（取流/内容/下载通用）。
     * 格式对齐官方抓包：com.phoenix.read/&lt;vc&gt; (Linux; U; Android &lt;os&gt;; zh_CN; &lt;model&gt;; Build/&lt;display&gt;; Cronet/...)
     */
    public String userAgentCronet() {
        return "com.phoenix.read/" + versionCode
                + " (Linux; U; Android " + osVersion
                + "; zh_CN; " + deviceType
                + "; Build/" + buildDisplay
                + "; Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08)";
    }

    /** 简式 UA（取流常规头那一版，带 tt-ok 尾巴）。 */
    public String userAgentSimple() {
        return "com.phoenix.read/" + versionCode
                + " (Linux; U; Android " + osVersion
                + "; zh_CN_#Hans; " + deviceType
                + "; Build/" + buildDisplay
                + ";tt-ok/3.12.13.20)";
    }

    /** 注册接口 UA（无 Cronet，带 Build；与 {@link DeviceRegister} 原格式一致）。 */
    public String userAgentRegister() {
        return "com.phoenix.read/" + versionCode
                + " (Linux; U; Android " + osVersion
                + "; zh_CN; " + deviceType
                + "; Build/" + buildDisplay + ")";
    }

    // ------------------------------------------------------------------ 装配

    /**
     * 写业务 query 的画像段（顺序与旧 SignedRequest 完全一致，避免改动签名入参顺序）。
     * aid/app_name/ac 这类非画像字段仍由调用点自己加。
     */
    public void putQuery(okhttp3.HttpUrl.Builder b) {
        b.addQueryParameter("version_code", String.valueOf(versionCode));
        b.addQueryParameter("version_name", versionName);
        b.addQueryParameter("manifest_version_code", String.valueOf(versionCode));
        b.addQueryParameter("update_version_code", String.valueOf(versionCode));
        b.addQueryParameter("channel", channel);
        b.addQueryParameter("device_platform", "android");
        b.addQueryParameter("os", "android");
        b.addQueryParameter("ssmix", "a");
        b.addQueryParameter("device_type", deviceType);
        b.addQueryParameter("device_brand", deviceBrand);
        b.addQueryParameter("language", "zh");
        b.addQueryParameter("os_api", osApi);
        b.addQueryParameter("os_version", osVersion);
        b.addQueryParameter("resolution", resolution);
        b.addQueryParameter("dpi", dpi);
    }

    /**
     * 覆盖取流 27 字段档案里的画像键。键已存在时 LinkedHashMap 不改插入位置，
     * 因此签名顺序（= defaultDeviceProfile 的插入顺序）保持不变。
     */
    public void putMap(Map<String, String> p) {
        if (p == null) return;
        String vc = String.valueOf(versionCode);
        p.put("version_code", vc);
        p.put("version_name", versionName);
        p.put("manifest_version_code", vc);
        p.put("update_version_code", vc);
        p.put("pv_player", vc);
        p.put("channel", channel);
        p.put("device_type", deviceType);
        p.put("device_brand", deviceBrand);
        p.put("os_version", osVersion);
        p.put("os_api", osApi);
        p.put("resolution", resolution);
        p.put("dpi", dpi);
        p.put("rom_version", romVersion);
    }

    /** 内容接口 query 前缀片段（TncHostSource 那种手拼 StringBuilder 的场合）。 */
    public String queryFragment() {
        String vc = String.valueOf(versionCode);
        return "&version_code=" + vc
                + "&version_name=" + versionName
                + "&manifest_version_code=" + vc
                + "&update_version_code=" + vc
                + "&channel=" + channel
                + "&device_type=" + deviceType
                + "&device_brand=" + deviceBrand
                + "&os_api=" + osApi
                + "&os_version=" + osVersion
                + "&resolution=" + resolution
                + "&dpi=" + dpi;
    }

    // ------------------------------------------------------------------ 诊断

    /**
     * 每个 src 只打印一次（Debug 包才打），避免刷屏。
     * 输出 {@code HgProfile vc=… dn=… model=… os_api=… channel=… src=<endpoint>}。
     */
    public void logOnce(String src) {
        if (!com.houg.tv.BuildConfig.DEBUG) return;
        String key = src == null ? "?" : src;
        synchronized (LOGGED) {
            if (!LOGGED.add(key)) return;
            if (LOGGED.size() > 128) return; // 防御：src 动态拼接时不无限增长
        }
        try {
            com.houg.tv.util.AppLog.INSTANCE.d(TAG,
                    "HgProfile vc=" + versionCode + " dn=" + versionName
                            + " model=" + deviceType + " os_api=" + osApi
                            + " channel=" + channel + " bits=" + processBits()
                            + " src=" + key);
        } catch (Throwable ignore) {
            // 日志失败绝不影响请求。
        }
    }
}
