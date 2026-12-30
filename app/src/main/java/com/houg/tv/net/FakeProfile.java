package com.houg.tv.net;

import com.houg.tv.BuildConfig;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 假设备档案（Redmi 25053RT47C 一组常量）的唯一存放点。
 *
 * <p>为什么单独一个类：这组值原先以散落硬编码的形式同时出现在「空体自愈通道」和
 * 「真实请求路径」里（共 12 处），结果注册、业务签名、探针、兜底全都以假机型上报，
 * 把线上成功率归因搅乱——假档案 3893 次请求只有 2 次成功（0.05%），
 * 真档案 5874 次有 166 次成功（2.83%）。现在：
 * <ul>
 *   <li>假值只在本类出现；</li>
 *   <li>真实请求路径一律取 {@link RealProfile}；</li>
 *   <li>空体自愈通道由 {@link #FAKE_PROFILE_ENABLED} 旁路，默认关闭。</li>
 * </ul>
 *
 * <p><b>仅 FAKE_PROFILE_ENABLED=true 时使用</b>：除 {@link #signingBaseline()} 这个
 * 签名对拍基线快照（12 条固定向量的输入，改动会让 {@code PlaybackSignerTest} 向量漂移）
 * 之外，本类任何取值都不允许进入真实请求。
 */
public final class FakeProfile {

    private FakeProfile() {
    }

    // ------------------------------------------------------------------ 开关

    /**
     * 空体自愈通道总开关：{@code false}（默认）= 永不使用假档案。
     *
     * <p>是 {@code static final boolean} 编译期常量：为 false 时 javac 会把
     * 「用假档案重打一次」的分支整段从字节码里折叠掉，32 位包里根本不存在这条路径；
     * 回滚只需把这里改回 true 重新编译。
     */
    public static final boolean FAKE_PROFILE_ENABLED = false;

    /**
     * 真实档案失败后是否仍允许用假档案补一次：{@code false}（默认）= 不允许。
     *
     * <p>与总开关同时为 true 才生效；只开总开关不会让自愈通道复活。
     */
    public static final boolean FAKE_PROFILE_RETRY_ONCE = false;

    // ------------------------------------------------------- 仅 FAKE_PROFILE_ENABLED=true 时使用

    public static final String MODEL = "25053RT47C";
    public static final String BRAND = "Redmi";
    public static final String MANUFACTURER = "Xiaomi";
    public static final String OS_VERSION = "16";
    public static final String OS_API = "36";
    public static final String HOST_ABI = "arm64-v8a";
    public static final String RESOLUTION = "1280*2772";
    public static final String DPI = "520";
    public static final String ROM_VERSION = "25053RT47C_16.0.3.0 release-keys";
    public static final String BUILD_ID = "BP2A.250605.031.A3";

    /**
     * 把这些常量整组写进请求档案（v5 空体自愈 flavor=1 的唯一入口）。
     *
     * <p>只在 {@link #FAKE_PROFILE_ENABLED}=true 时由调用方执行。
     */
    public static void applyTo(Map<String, String> profile) {
        if (profile == null) return;
        profile.put("device_type", MODEL);
        profile.put("device_brand", BRAND);
        profile.put("os_version", OS_VERSION);
        profile.put("os_api", OS_API);
        profile.put("host_abi", HOST_ABI);
        profile.put("resolution", RESOLUTION);
        profile.put("dpi", DPI);
        profile.put("rom_version", ROM_VERSION);
    }

    /**
     * 签名对拍基线：{@link com.houg.tv.sign.PlaybackSigner} 的 27 字段档案模板，
     * 也就是 {@code app/src/test/resources/signing.json} 那 12 条固定向量对应的取值。
     *
     * <p>历史值，<b>不得</b>当成请求档案用：真实请求路径拿到这份 map 后必须立刻用
     * {@link RealProfile#applyTo(Map)} 覆盖机型/系统/ABI/分辨率/ROM 这 8 个字段
     * （见 {@link RealProfile#playbackProfile()}）。保留原样是为了让签名对拍不漂移。
     *
     * <p>版本族（version_code / version_name / manifest_version_code /
     * update_version_code / pv_player）<b>不再硬编码官方 64 位包的 747 版本号</b>，
     * 改为从 {@link BuildConfig#METASEC_VC} / {@link BuildConfig#METASEC_VN} 派生：
     * 32 位包自动取 749 版本（与注入的 749 so、UA、取流 query 同口径），
     * 64 位包仍取 747 版本。原先是 32 位包里唯一还报 747 的地方，
     * 会造成「同进程两套版本口径」。
     */
    public static LinkedHashMap<String, String> signingBaseline() {
        LinkedHashMap<String, String> m = new LinkedHashMap<>();
        m.put("iid", "1905892595382586");
        m.put("device_id", "1905892595378490");
        m.put("ac", "wifi");
        m.put("channel", "69310258a");
        m.put("aid", "8662");
        m.put("app_name", "novelread");
        m.put("version_code", String.valueOf(BuildConfig.METASEC_VC));
        m.put("version_name", BuildConfig.METASEC_VN);
        m.put("device_platform", "android");
        m.put("os", "android");
        m.put("ssmix", "a");
        m.put("device_type", MODEL);
        m.put("device_brand", BRAND);
        m.put("language", "zh");
        m.put("os_api", OS_API);
        m.put("os_version", OS_VERSION);
        m.put("manifest_version_code", String.valueOf(BuildConfig.METASEC_VC));
        m.put("resolution", RESOLUTION);
        m.put("dpi", DPI);
        m.put("update_version_code", String.valueOf(BuildConfig.METASEC_VC));
        m.put("host_abi", HOST_ABI);
        m.put("dragon_device_type", "phone");
        m.put("pv_player", String.valueOf(BuildConfig.METASEC_VC));
        m.put("compliance_status", "0");
        m.put("need_personal_recommend", "1");
        m.put("player_so_load", "1");
        m.put("is_android_pad_screen", "0");
        return m;
    }
}
