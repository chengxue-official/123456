package com.houg.tv.sign;

import java.util.HashMap;
import java.util.Map;

import okhttp3.HttpUrl;

/**
 * HG App 接口请求装配：固定 query 参数 + device_id/iid + _rticket + X-Argus 签名族。
 * 身份只认 {@link DeviceRegister} 注册下发的这一对（持久化；未注册时进程内随机兜底，
 * 注册成功后自动覆盖）。Cookie 也来自注册下发的 Set-Cookie。
 * 取流接口（video_model/v1）另有 {@link PlaybackSigner} 专用签名。
 */
public final class SignedRequest {

    /** 主域名；实际使用时优先走 {@link HostPool}（多域名容灾）。 */
    public static final String BASE_URL = "https://api5-normal-sinf\u006fnlineb.fqn\u006fvel.com";

    public final HttpUrl url;
    public final Map<String, String> headers;
    public final byte[] body;
    /** 本次请求使用的域名（带 https:// 前缀），供调用方做成功/失败上报。 */
    public final String baseUrl;

    public SignedRequest(String path, byte[] body) {
        this(path, body, false, null);
    }

    /**
     * @param comment 评论（弹幕）接口走专用签名：X-SS-STUB 置空 + X-Argus/X-Ladon +
     *                Comment-Source/Server-Channel 头（对齐 Go signHgCommentRequest）。
     */
    public SignedRequest(String path, byte[] body, boolean comment) {
        this(path, body, comment, null);
    }

    /**
     * @param baseUrl 指定接口域名（如 https://api5-normal-lf.fqn\u006fvel.com）；传 null 用 HostPool 当前首选。
     */
    public SignedRequest(String path, byte[] body, boolean comment, String baseUrl) {
        this.body = body == null ? new byte[0] : body;
        String base = (baseUrl == null || baseUrl.isEmpty()) ? HostPool.current() : baseUrl;
        this.baseUrl = base;
        long now = System.currentTimeMillis();

        HttpUrl.Builder b = HttpUrl.parse(base + path).newBuilder();
        b.addQueryParameter("aid", "8662");
        b.addQueryParameter("app_name", "novelread");
        if (DeviceProfile.UNIFY_PROFILE) {
            // 统一画像：与取流/注册同一个 DeviceProfile（真实 Build + BuildConfig.METASEC_VC + 69310258a）。
            DeviceProfile.get().putQuery(b);
            DeviceProfile.get().logOnce("business");
        } else {
            b.addQueryParameter("version_code", PlaybackSigner.versionCodeStr());
            b.addQueryParameter("version_name", PlaybackSigner.msVersionName());
            b.addQueryParameter("manifest_version_code", PlaybackSigner.versionCodeStr());
            b.addQueryParameter("update_version_code", PlaybackSigner.versionCodeStr());
            b.addQueryParameter("channel", "update_64");
            b.addQueryParameter("device_platform", "android");
            b.addQueryParameter("os", "android");
            b.addQueryParameter("ssmix", "a");
            // 硬件字段（型号/品牌/系统 API/系统版本/分辨率/dpi）一律取真机值。
            // 这几项历史上写死成假档案（25053RT47C / Redmi / os_api 36 / os_version 16 /
            // 1280*2772 / dpi 520），与 v5 取流通道用 Build+DisplayMetrics 报的真机值直接
            // 冲突：同一条设备连接上，内容接口自称红米手机，取流接口自称机顶盒。
            // ★ 合并 fix/real-device-fields：本分支原来走 com.houg.tv.net.RealProfile，
            //   合并后统一收口到 RealDeviceFields（唯一硬件取值口），回滚仍由
            //   TRUE_DEVICE_FIELDS_ALWAYS 一个开关管。详见 docs/qa/32bit/real-device-fields.md。
            b.addQueryParameter("device_type", RealDeviceFields.model());
            b.addQueryParameter("device_brand", RealDeviceFields.brand());
            b.addQueryParameter("language", "zh");
            b.addQueryParameter("os_api", RealDeviceFields.osApi());
            b.addQueryParameter("os_version", RealDeviceFields.osVersion());
            b.addQueryParameter("resolution", RealDeviceFields.resolution());
            b.addQueryParameter("dpi", RealDeviceFields.dpi());
        }
        b.addQueryParameter("ac", "wifi");
        String dmDev = comment ? danmakuDeviceId() : null;
        b.addQueryParameter("device_id", dmDev != null ? dmDev : deviceId());
        b.addQueryParameter("iid", dmDev != null ? dmDev : iid());
        b.addQueryParameter("_rticket", String.valueOf(now));
        // 身份日志（HgIdent）：内容接口一次会话要拼几十次身份，用 stampOnce 只在身份
        // 变化时写一行，避免把 AppLog 的 200 行环形缓冲刷掉播放失败的现场。
        RealDeviceFields.logIdentity(
                RealDeviceFields.TRUE_DEVICE_FIELDS_ALWAYS ? "real" : "fake");

        HttpUrl built = b.build();
        String rawQuery = built.encodedQuery();

        Map<String, String> h = new HashMap<>();
        h.put("User-Agent", DeviceProfile.UNIFY_PROFILE
                ? DeviceProfile.get().userAgentCronet()
                : XGorgon.USER_AGENT);
        h.put("Accept", "application/json");
        h.put("X-XS-From-Web", "0");
        h.put("Sdk-Version", "2");
        h.put("Content-Type", "application/json; charset=utf-8");
        // 弹幕接口走质量档更高的身份，Cookie 是本设备注册下发的，与弹幕 query 身份不同，
        // 不能带（否则按 Cookie 里的 install_id 判回低质档）。
        if (!comment) {
            String cookie = DeviceRegister.cookieHeader();
            if (!cookie.isEmpty()) {
                h.put("Cookie", cookie);
            }
        }

        if (comment) {
            HgCommentSign.Result sign = HgCommentSign.sign(rawQuery, now);
            h.put("Comment-Source", "601");
            h.put("Server-Channel", "1000");
            h.put("X-Khronos", sign.xKhronos);
            h.put("X-SS-STUB", "");
            h.put("X-Gorgon", sign.xGorgon);
            h.put("X-SS-Req-Ticket", sign.xReqTicket);
            h.put("X-Argus", sign.xArgus);
            h.put("X-Ladon", sign.xLadon);
        } else {
            // 内容接口（栏目/详情）实测门槛是 X-Argus：纯 Gorgon 一律 200 空 body，
            // 混用 Gorgon+Argus 也是空 body，只有「纯 Argus 族」或「纯评论签名」有数据。
            // 这里与评论接口同源生成 Argus/Ladon，但不带 Comment-Source/Server-Channel、不带 Gorgon/STUB。
            HgCommentSign.Result sign = HgCommentSign.sign(rawQuery, now);
            h.put("X-Khronos", sign.xKhronos);
            h.put("X-SS-Req-Ticket", sign.xReqTicket);
            h.put("X-Argus", sign.xArgus);
            h.put("X-Ladon", sign.xLadon);
        }

        this.url = built;
        this.headers = h;
        if (DeviceProfile.UNIFY_PROFILE) {
            // 每个 endpoint 只打一行（Debug 包），用于对拍「同进程只有一套画像」。
            DeviceProfile.get().logOnce(comment ? "comment" : "content");
        }
    }

    /** 弹幕质量高的已注册身份（2026-12-22 实测：普通随机身份只回 5~11 条，这批稳定 127~180 条）。
     *  仅用于弹幕接口；取流/内容接口仍走当前设备注册身份，互不影响。 */
    private static final String[] DANMAKU_VIP_DEVICES = {
            "4060920009744880", "401745312222875", "3869933498889721",
            "3234600144636375", "3920181541518668", "7183937036932093",
            "1598013963811833", "2935020102626649", "3497970056828217",
            "2372070149986729", "3427600285324176", "9384055893226262",
            "4725512089567620", "6647858036824717", "2330860039137921",
    };

    private static final java.util.concurrent.atomic.AtomicInteger DANMAKU_VIP_IDX =
            new java.util.concurrent.atomic.AtomicInteger(0);

    private static String danmakuDeviceId() {
        int idx = Math.abs(DANMAKU_VIP_IDX.getAndIncrement()) % DANMAKU_VIP_DEVICES.length;
        return DANMAKU_VIP_DEVICES[idx];
    }

    public static String deviceId() { return DeviceRegister.deviceId(); }
    public static String iid() { return DeviceRegister.installId(); }
}
