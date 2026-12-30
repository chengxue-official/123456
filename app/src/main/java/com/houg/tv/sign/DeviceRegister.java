package com.houg.tv.sign;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;

import com.houg.tv.util.AppLog;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * 设备注册。
 *
 * HG内容接口按设备放行：搜索必须用服务端注册过的 device_id + install_id 对，
 * 播放要求 device_id 不在黑名单。注册本身匿名，无需账号，一次请求完成。
 * 本请求【不带任何签名头】（x-gorgon/x-khronos/x-ladon/x-argus/helios/medusa 都不发，
 * query 里也不带 ts/_rticket），发了反而被判异常客户端。
 *
 * 协议事实（抓包确认，功能性事实不受版权保护，本实现为独立编写）：
 *  1) POST https://log5-applog-lf.fqn\u006fvel.com/service/2/device_register/
 *       ?tt_data=a&cronet_version=8d40f833_2026-03-03
 *       &ttnet_version=4.2.243.31-douyin&use_store_region_cookie=1
 *     （is.snssdk.com 等价）
 *  2) 头：Content-Type: application/octet-stream;tt-data=a / log-encode-type: gzip /
 *     x-ss-dp: 8662 / x-ss-req-ticket: 毫秒 / x-vc-bdturing-sdk-version: 4.0.3.cn /
 *     lc: 101 / sdk-version: 2 / passport-sdk-version: 5051452 /
 *     x-neptune: -8|50:51:59:30:40:47:49:39 / x-ss-stub: body 的 MD5 大写 /
 *     User-Agent: com.phoenix.read/74732 (...)
 *  3) body = ttEncrypt(gzip(JSON))，原始二进制（发 base64 文本必回 device_id=0）：
 *     MAGIC(74 63 05 10 00 00) || rnd[32] ||
 *     AES-128-CBC(key = SHA512(SHA512(rnd) || KDF_SALT)[0:16],
 *                 iv  = SHA512(SHA512(rnd) || KDF_SALT)[16:32],
 *                 明文 = PKCS7(SHA512(gz) || gz))
 *     KDF_SALT = hex "4dd4c2e6...dd58"（见常量）
 *  4) JSON：{"magic_tag":"ss_app_log","header":{...50 字段...},"_gen_time":毫秒}
 *     不带 install_id/device_id（由服务端下发）；
 *     os_version 必须是字符串（数字必失败）。
 *  5) 响应：device_id/install_id（数字或 *_str 字符串，优先取 *_str）+ device_token
 *     + Set-Cookie（store-region/install_id/ttreq），后续请求要带上 Cookie。
 *     判成功：两个 id 都存在且非 0；回 device_id=0 即被拒。
 *  6) 响应可能 gzip/brotli 压缩——不要手动设 accept-encoding，
 *     OkHttp 自己加的头才会透明解压；此处再兜一手 gzip 魔数嗅探。
 */
public final class DeviceRegister {

    /** 注册接口路径 + query（各主机一致）。 */
    private static final String REGISTER_PATH =
            "/service/2/device_register/"
                    + "?tt_data=a&cronet_version=8d40f833_2026-03-03"
                    + "&ttnet_version=4.2.243.31-douyin&use_store_region_cookie=1";

    /**
     * 注册主机（按优先级逐个回退）。
     *
     * <p>单主机硬绑定的代价实测过：海信 VIDAA 电视上 {@code log5-applog-lf.fqn\u006fvel.com}
     * 解析不到（同一次日志里 {@code h\u006fnggu\u006f.kdns.fr} 也报 Unable to resolve host），
     * 注册永远失败 → 播放接口只回 200 空 body → 只能落到网页版前 3 集免费直链。
     * 三个主机都是等价的匿名注册入口（前两个为抓包确认，第三个见类注释 1）。
     */
    private static final String[] REGISTER_HOSTS = {
            "https://log5-applog-lf.fqn\u006fvel.com",
            "https://log.snssdk.com",
            "https://is.snssdk.com",
    };

    /**
     * 注册请求头 UA：与注册 body / query 的硬件字段同源（{@link RealDeviceFields#appUa()}）。
     * 原来写死 "Android 16; zh_CN; 25053RT47C; Build/BP2A…"，与同一请求 body 里已换成真机的
     * os_version/os_api/device_model/device_brand 自相矛盾（同一请求自称两块设备）。
     *
     * <p>★ 合并裁决（fix/ua-consistency × 统一档案实验）：UNIFY_PROFILE 开时仍先走统一档案 UA
     * （原行为，{@link com.houg.tv.net.RealProfile#registerUa()}），否则走
     * RealDeviceFields.appUa()；后者自身再受 {@link RealDeviceFields#UA_CONSISTENT} 控制。
     */
    private static final String REGISTER_UA = DeviceProfile.UNIFY_PROFILE
            ? com.houg.tv.net.RealProfile.registerUa()
            : RealDeviceFields.appUa();

    /** ttEncrypt 魔数（6 字节）。 */
    private static final byte[] MAGIC = {0x74, 0x63, 0x05, 0x10, 0x00, 0x00};

    /** 密钥派生盐（64 字节，hex 摘自抓包请求的功能性常量）。 */
    private static final byte[] KDF_SALT = hexDecode(
            "4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524"
                    + "f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58");

    /**
     * 注册画像：型号/品牌/厂商/系统版本/系统 API/分辨率/dpi 不再在这里写死，
     * 真机取值统一走 {@link RealDeviceFields}（唯一硬件取值口，见 registerHeader 处）；
     * 旧值留在 {@code RealDeviceFields.LEGACY_*}，只供 {@code TRUE_DEVICE_FIELDS_ALWAYS=false}
     * 回滚时返回。历史值 {@code 25053RT47C / Redmi / Xiaomi / 16 / 36 / 1280*2772 / 520}
     * 是散落的假机型硬编码，已收进 RealDeviceFields 的 LEGACY_*。
     *
     * <p>★ 2026-12-29（合并 fix/real-device-fields 到 32 位集成线）：这里只剩 cpu_abi 一项。
     * 它刻意<b>不</b>跟随 {@link RealDeviceFields}（RealDeviceFields 不含 ABI），
     * 取本机真实 ABI（{@code RealProfile.hostAbi()}）：32 位包连 {@code custom.host_bit}
     * 都按真机报 32，cpu_abi 再写死 arm64-v8a 会让注册头内部自相矛盾——正是本线要消灭
     * 的那一类问题（注册自称 64 位、实际跑在 armeabi-v7a 机顶盒上）。
     * 0330ef2 原本主张此处写死 arm64-v8a（理由是纯 32 位电视上报真 ABI 会 200 空体），
     * 但 fix32-abi 的实测结论（docs/qa/32bit/fix32-abi.md、abi32-truth.md）表明 host_abi
     * 与 is_64_* 都不是空 body 的判别量，四个变体全部出流；故 32 位线保留真机 ABI。
     * 若真机回归发现注册/取流空体，优先用 AbiExp 变体回滚，而不是改回假 ABI。
     */
    private static final String PROFILE_CPU_ABI = com.houg.tv.net.RealProfile.hostAbi();
    /** 与播放画像（PlaybackSigner/SignedRequest）保持一致：注册时声明为手机端。 */
    private static final String PROFILE_DRAGON_DEVICE_TYPE = "phone";

    private static final Object LOCK = new Object();
    private static final SecureRandom RANDOM = new SecureRandom();

    /** 注册整体失败后的冷却期：避免每次切集都重打全部主机，把网络差的电视拖到起播超时。 */
    private static final long REGISTER_COOLDOWN_MS = 60_000L;

    /** 单次注册流程的总耗时上限（ms）：3 轮 × 3 host 全超时 = 254s，必须封顶。 */
    private static final long REGISTER_TOTAL_BUDGET_MS = 20_000L;

    /**
     * 设备身份有效期：超过后自动弃用并注册新身份（等价于用户卸载重装）。
     *
     * <p>线上实证（2026-10-26 VIDAA）：同一台电视旧身份打播放接口全 200 空 body，
     * 卸载重装拿到新身份后立即恢复——服务端会周期性把旧 device_id 判废，而身份
     * 永久持久化、永不自愈，导致「过几天突然全都不能看」。7 天是经验值：
     * 覆盖「用几周后失效」的用户，又不会频繁重注册触发风控。
     */
    private static final long IDENTITY_TTL_MS = 7L * 24 * 60 * 60 * 1000;

    private static Context appContext;
    private static Result cached;      // 进程内缓存（避免每次读 prefs）
    private static String lastError = "";
    private static volatile long lastFailedAt = 0L;

    private static volatile String fallbackDeviceId;
    private static volatile String fallbackIid;

    /** 注册结果。 */
    public static final class Result {
        public final String deviceId;
        public final String installId;
        public final String deviceToken;   // 可能为空
        public final String cookieHeader;  // 拼好的 Cookie 头值（可能为空）
        /**
         * 注册响应里的 klink_egdi：SDK 按设备签发的不透明串，与 device_id 一一绑定。
         * 取流 query 必须带与本请求 did 配对的那一份，否则网关静默丢弃
         * （HTTP 200 + Content-Length 0，业务层根本没执行）。
         */
        public final String klinkEgdi;     // 可能为空（旧版本身份无此字段）
        /** 本次身份注册时上报的 cdid（客户端设备 UUID），必须与该 did 配对使用。 */
        public final String cdid;          // 可能为空（旧版遗留）
        /** 身份的出生/首次注册时间戳（ms），用于计算「已养时长」；未知为 0。 */
        public final long bornAt;
        public final boolean alreadyRegistered;

        Result(String deviceId, String installId, String deviceToken,
               String cookieHeader, boolean alreadyRegistered) {
            this(deviceId, installId, deviceToken, cookieHeader, "", "", 0L, alreadyRegistered);
        }

        Result(String deviceId, String installId, String deviceToken,
               String cookieHeader, String klinkEgdi, boolean alreadyRegistered) {
            this(deviceId, installId, deviceToken, cookieHeader, klinkEgdi, "", 0L, alreadyRegistered);
        }

        Result(String deviceId, String installId, String deviceToken,
               String cookieHeader, String klinkEgdi, String cdid, long bornAt,
               boolean alreadyRegistered) {
            this.deviceId = deviceId;
            this.installId = installId;
            this.deviceToken = deviceToken;
            this.cookieHeader = cookieHeader;
            this.klinkEgdi = klinkEgdi == null ? "" : klinkEgdi;
            this.cdid = cdid == null ? "" : cdid;
            this.bornAt = bornAt;
            this.alreadyRegistered = alreadyRegistered;
        }
    }

    private DeviceRegister() {
    }

    /** App 启动时注入上下文（读落盘身份用），必须在首次构造 NetClient 之前。 */
    public static void attach(Context context) {
        appContext = context.getApplicationContext();
    }

    public static boolean registered() {
        return load() != null;
    }

    public static String deviceId() {
        Result r = load();
        if (r != null) return r.deviceId;
        return fallbackRandom()[0];
    }

    public static String installId() {
        Result r = load();
        if (r != null) return r.installId;
        return fallbackRandom()[1];
    }

    /** 已注册时的 Cookie 头值；未注册返回空串。 */
    public static String cookieHeader() {
        Result r = load();
        return r == null ? "" : r.cookieHeader;
    }

    /** 当前身份配对的 cdid（注册时上报的 UUID）：优先取当前 Result 自带 cdid，绝不用别的身份的 cdid。 */
    public static String cdid() {
        Context ctx = appContext;
        if (ctx == null) return "";
        try {
            Result r = load();
            if (r != null && !r.cdid.isEmpty()) return r.cdid;
            String saved = prefs().getString("registered-cdid", "");
            if (!saved.isEmpty()) return saved;
            return prefs().getString("cdid", "");
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 当前身份对应的 klink_egdi（注册响应下发，与 device_id 一一绑定）。
     *
     * <p>取流 query 里的 klink_egdi 必须与 device_id 配对：用写死的官方样例值配自注册
     * did，网关会静默丢弃（HTTP 200 + Content-Length 0）。未注册/旧版本身份返回空串，
     * 调用方自行决定回退策略。
     */
    public static String klinkEgdi() {
        Context ctx = appContext;
        if (ctx == null) return "";
        try {
            return prefs().getString("registered-klink-egdi", "");
        } catch (Throwable t) {
            return "";
        }
    }

    public static String lastError() {
        return lastError;
    }

    /**
     * 确保已注册：已注册直接返回；未注册同步注册（一把锁收敛并发）。
     * 整体失败后有 [REGISTER_COOLDOWN_MS] 冷却：冷却期内直接抛出缓存的原因，
     * 不再重打全部主机（否则每次切集都要付一遍全部主机的连接/DNS 超时代价）。
     * 失败抛出，由调用方决定是否降级继续（播放可继续用随机身份尝试）。
     */
    public static Result ensureRegistered(OkHttpClient client) throws Exception {
        Result r = load();
        if (r != null) return r;
        synchronized (LOCK) {
            r = load();
            if (r != null) return r;
            if (lastFailedAt != 0L) {
                long since = System.currentTimeMillis() - lastFailedAt;
                if (since < REGISTER_COOLDOWN_MS) {
                    throw new Exception("设备注册冷却中（"
                            + (REGISTER_COOLDOWN_MS - since) / 1000 + "s 后自动重试）：" + lastError);
                }
            }
            return registerNow(client);
        }
    }

    /**
     * 执行一次注册（无论是否已注册都重发）。
     *
     * <p>失败重试共 3 轮，每轮内按 [REGISTER_HOSTS] 逐个主机回退（DNS 解析失败 /
     * 域名被拦时立刻换下一个，不等超时兜圈子）；轮与轮之间短退避。
     * 全部主机全部轮次都失败才抛出，且 {@link #lastError()} 会带上
     * 「尝试过哪些主机 + 最后一条错误」，供日志页与播放失败提示直接定位。
     */
    public static Result registerNow(OkHttpClient client) throws Exception {
        // BUG-106：与 ensureRegistered 共用同一把锁。播放自动换身份（NetClient 第 1 轮
        // 全空 body）与日志页「重置身份」按钮可能并发进入；无锁时两条注册流程会交错
        // save()，一方刚拿到的新身份又被另一方覆盖 → 请求签名用 A、Cookie 是 B，两边
        // 一起失败。Java 监视器可重入，ensureRegistered 持锁调用本方法不受影响。
        synchronized (LOCK) {
            return registerNowLocked(client);
        }
    }

    private static Result registerNowLocked(OkHttpClient client) throws Exception {
        Throwable last = null;
        final long deadline = System.currentTimeMillis() + REGISTER_TOTAL_BUDGET_MS;
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (System.currentTimeMillis() >= deadline) {
                AppLog.INSTANCE.e("DeviceRegister", "注册预算耗尽，放弃剩余轮次 attempt=" + attempt, null);
                break;
            }
            for (String host : REGISTER_HOSTS) {
                if (System.currentTimeMillis() >= deadline) {
                    AppLog.INSTANCE.e("DeviceRegister", "注册预算耗尽，放弃剩余主机 host=" + host, null);
                    break;
                }
                try {
                    Result r = doRegister(client, host + REGISTER_PATH);
                    lastError = "";
                    lastFailedAt = 0L;
                    save(r);
                    AppLog.INSTANCE.d("DeviceRegister", "注册成功 device_id=" + r.deviceId
                            + " install_id=" + r.installId
                            + " host=" + host
                            + (r.alreadyRegistered ? "（已存在设备）" : "（新建设备）")
                            + (attempt > 1 ? "（第 " + attempt + " 轮）" : ""));
                    AppLog.INSTANCE.setInterfaceInfo(SignedRequest.BASE_URL, r.deviceId, r.installId);
                    return r;
                } catch (Throwable t) {
                    last = t;
                    AppLog.INSTANCE.e("DeviceRegister", "注册失败 host=" + host
                            + "（第 " + attempt + "/3 轮）", t);
                }
            }
            if (attempt < 3) {
                try {
                    Thread.sleep(800L * attempt); // 短退避，避免连续打同一批接口
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw ie;
                }
            }
        }
        lastError = "已尝试主机 " + Arrays.toString(REGISTER_HOSTS)
                + "，最后错误：" + (last == null ? "未知" : last.getMessage() == null ? last.toString() : last.getMessage());
        lastFailedAt = System.currentTimeMillis();
        AppLog.INSTANCE.e("DeviceRegister", "设备注册最终失败：" + lastError, last);
        if (last instanceof Exception) throw (Exception) last;
        throw new Exception(last);
    }

    /* ==================== 请求构造与响应解析 ==================== */

    private static Result doRegister(OkHttpClient client, String url) throws Exception {
        return doRegister(client, url, false);
    }

    /**
     * @param freshClientIds true = 用全新的 cdid/openudid/clientudid 注册（备用身份用），
     *                       且不覆盖当前主身份的设备特征。复用旧特征时服务端会回同一个
     *                       device_id，等于没有备用身份。
     */
    private static Result doRegister(OkHttpClient client, String url, boolean freshClientIds) throws Exception {
        long now = System.currentTimeMillis();
        // 注册是这个 device_id 的「出身」：它上报的版本/机型/channel 必须与之后所有业务接口
        // 完全一致，否则同进程两套画像（修复前：注册 74732/25053RT47C/API36，取流 74932/本机/API28）。
        final DeviceProfile dp = DeviceProfile.UNIFY_PROFILE ? DeviceProfile.get() : null;
        if (dp != null) dp.logOnce("register");

        JSONObject header = new JSONObject();
        header.put("display_name", "HG免费短剧");
        header.put("aid", 8662);
        header.put("channel", dp != null ? dp.channel : "69310258a");
        header.put("package", "com.phoenix.read");
        header.put("version_code", DeviceProfile.UNIFY_PROFILE && dp != null
                ? dp.versionCode : PlaybackSigner.versionCodeInt());
        header.put("app_version", DeviceProfile.UNIFY_PROFILE && dp != null
                ? dp.versionName : PlaybackSigner.msVersionName());
        header.put("sdk_version", "3.7.0-rc.34-fanqie-xiaoshuo");
        header.put("sdk_target_version", 29);
        header.put("git_hash", "3a88f4e");
        header.put("release_build", "b5e187f");
        header.put("os", "Android");
        // 硬件字段：UNIFY_PROFILE 打开时与 DeviceProfile（注册/取流/内容同一画像）一致；
        // 只有关掉统一画像时才落到 RealDeviceFields 的真机取值口。
        // ★ 合并 fix/real-device-fields：兜底从 PROFILE_* 常量改为 RealDeviceFields.*
        //   （唯一硬件取值口），display_density 也由写死的 "xxhdpi" 改为按密度桶实算。
        //   两者读的是同一台真机，差异只在「Build 读不到时」的历史兜底值。
        header.put("os_version", dp != null ? dp.osVersion : RealDeviceFields.osVersion()); // 字符串！
        header.put("os_api", dp != null ? Integer.parseInt(dp.osApi) : RealDeviceFields.osApiInt());
        header.put("device_model", dp != null ? dp.deviceType : RealDeviceFields.model());
        header.put("device_brand", dp != null ? dp.deviceBrand : RealDeviceFields.brand());
        header.put("device_manufacturer", dp != null ? dp.deviceManufacturer : RealDeviceFields.manufacturer());
        header.put("cpu_abi", PROFILE_CPU_ABI);
        header.put("density_dpi", dp != null ? Integer.parseInt(dp.dpi) : RealDeviceFields.dpiInt());
        header.put("display_density", RealDeviceFields.densityClass());
        header.put("resolution", dp != null ? dp.resolution : RealDeviceFields.resolution());
        header.put("language", "zh");
        header.put("timezone", 8);
        header.put("access", "wifi");
        header.put("carrier", "CHINA MOBILE");
        header.put("mcc_mnc", "46000");
        header.put("rom", dp != null ? dp.romVersion : rom());
        header.put("rom_version", dp != null ? dp.romVersion : romVersion());
        header.put("cdid", freshClientIds ? newUuid() : prefs().getString("cdid", newUuid()));
        header.put("sig_hash", "56a962410c494bbaf0b58dba20cae56f");
        header.put("openudid", freshClientIds ? random16() : openudid());
        header.put("clientudid", freshClientIds ? newUuid() : prefs().getString("clientudid", newUuid()));
        header.put("region", "CN");
        header.put("tz_name", TimeZone.getDefault().getID());
        header.put("tz_offset", TimeZone.getDefault().getRawOffset());
        header.put("sim_region", "cn");
        header.put("sim_serial_number", new JSONArray());
        header.put("oaid_may_support", false);
        header.put("req_id", UUID.randomUUID().toString());
        header.put("device_platform", "android");
        JSONObject custom = new JSONObject();
        custom.put("account_region_src", "fallback");
        // 真实位宽：32 位包（abiTarget=32）不再声明成 64 位设备。
        custom.put("host_bit", com.houg.tv.net.RealProfile.is64Bit() ? 64 : 32);
        custom.put("account_region", "cn");
        custom.put("dragon_device_type", PROFILE_DRAGON_DEVICE_TYPE);
        header.put("custom", custom);
        header.put("pre_installed_channel", "");
        header.put("apk_first_install_time", firstInstallTime());
        header.put("is_system_app", 0);
        header.put("sdk_flavor", "china");
        header.put("guest_mode", 0);
        // 身份日志（HgIdent）：注册是「这台设备是谁」的第一次声明，必须留一行，
        // 线上才能比对「注册时的硬件值」与「取流 query 的硬件值」是不是同一台机器。
        // 注册本身很便宜（缓存 + 60s 冷却），这里不做去重，每次注册都写。
        RealDeviceFields.stamp(null,
                RealDeviceFields.TRUE_DEVICE_FIELDS_ALWAYS ? "real" : "fake");

        JSONObject root = new JSONObject();
        root.put("magic_tag", "ss_app_log");
        root.put("header", header);
        root.put("_gen_time", now);
        byte[] json = root.toString().getBytes("UTF-8");
        // 主身份才固化 cdid/openudid/clientudid；备用身份用一次性特征，不能污染主身份
        if (!freshClientIds) persistClientIds(header); // 固化为的是重试时设备特征稳定

        byte[] body = ttEncrypt(gzip(json));

        Request.Builder rb = new Request.Builder().url(url)
                .post(RequestBody.create(
                        MediaType.parse("application/octet-stream;tt-data=a"), body))
                .header("Content-Type", "application/octet-stream;tt-data=a")
                .header("log-encode-type", "gzip")
                .header("x-ss-dp", "8662")
                .header("x-ss-req-ticket", String.valueOf(now))
                .header("x-vc-bdturing-sdk-version", "4.0.3.cn")
                .header("lc", "101")
                .header("sdk-version", "2")
                .header("passport-sdk-version", "5051452")
                .header("x-neptune", "-8|50:51:59:30:40:47:49:39")
                .header("x-ss-stub", XGorgon.ssStub(body))
                .header("User-Agent", DeviceProfile.UNIFY_PROFILE
                        ? DeviceProfile.get().userAgentRegister()
                        : REGISTER_UA);
        // 刻意不加签名头、不加 accept-encoding（见类注释 6）

        Response resp = client.newCall(rb.build()).execute();
        try {
            byte[] raw = resp.body() == null ? new byte[0] : resp.body().bytes();
            if (raw.length >= 2 && raw[0] == 0x1f && raw[1] == (byte) 0x8b) {
                // OkHttp 未透明解压时的兜底（gzip 魔数）
                try (GZIPInputStream gz = new GZIPInputStream(new java.io.ByteArrayInputStream(raw))) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = gz.read(buf)) > 0) out.write(buf, 0, n);
                    raw = out.toByteArray();
                }
            }
            if (resp.code() != 200) {
                throw new IllegalStateException("HTTP " + resp.code()
                        + " body=" + excerpt(raw));
            }
            JSONObject jo = new JSONObject(new String(raw, "UTF-8"));
            String dev = pickId(jo, "device_id_str", "device_id");
            String iid = pickId(jo, "install_id_str", "install_id");
            if (!validId(dev) || !validId(iid)) {
                throw new IllegalStateException("注册被拒 device_id=" + dev
                        + " install_id=" + iid + " body=" + excerpt(raw));
            }
            String token = jo.optString("device_token", "");
            // klink_egdi 与 device_id 一一绑定，必须随身份一起持久化，取流 query 要用它。
            String klink = jo.optString("klink_egdi", "");
            return new Result(dev, iid, token, cookieHeader(resp), klink,
                    header.optString("cdid", ""), System.currentTimeMillis(), false);
        } finally {
            resp.close();
        }
    }

    /**
     * ttEncrypt：MAGIC || rnd[32] || AES-128-CBC(key/iv 派生自 SHA512(SHA512(rnd)||SALT))。
     * 明文 = PKCS7(SHA512(data) || data)，PKCS7 由 JCE PKCS5Padding 等价完成。
     */
    static byte[] ttEncrypt(byte[] data) throws Exception {
        SecureRandom sr = new SecureRandom();
        byte[] rnd = new byte[32];
        sr.nextBytes(rnd);
        byte[] h = sha512(concat(sha512(rnd), KDF_SALT));
        byte[] key = Arrays.copyOfRange(h, 0, 16);
        byte[] iv = Arrays.copyOfRange(h, 16, 32);

        ByteArrayOutputStream plain = new ByteArrayOutputStream(data.length + 64);
        plain.write(sha512(data));
        plain.write(data);

        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                new IvParameterSpec(iv));
        byte[] ct = cipher.doFinal(plain.toByteArray());

        ByteArrayOutputStream out = new ByteArrayOutputStream(MAGIC.length + rnd.length + ct.length);
        out.write(MAGIC);
        out.write(rnd);
        out.write(ct);
        return out.toByteArray();
    }

    /* ==================== 持久化 ==================== */

    private static Result load() {
        if (cached != null) return cached;
        Context ctx = appContext;
        if (ctx == null) return null;
        SharedPreferences p = prefs();
        String dev = p.getString("registered-device-id", "");
        String iid = p.getString("registered-install-id", "");
        if (dev.isEmpty() || iid.isEmpty()) return null;
        long savedAt = p.getLong("registered-time", 0L);
        String cdid = p.getString("registered-cdid", "");
        if (cdid.isEmpty()) cdid = p.getString("cdid", "");
        // 2.1.7.3：永不因「满 7 天」或「缺 klink_egdi」销毁当前身份。
        // 实测：1154h(48 天) 的备用身份第一枪 metasec 就出 4550B，切过去 1 秒后因旧槽无 klink
        // 被这里 clearIdentity() 清成未注册 → 重新注册 0h 新身份 → 全 200 空体。
        // klink 为空就不带 klink_egdi（网关并不要求必填，ufvtl1e5uf 无 klink 7/7 成功），
        // 老身份只要不被自动清掉，就还有出流机会。
        Result r = new Result(dev, iid,
                p.getString("registered-token", ""),
                p.getString("registered-cookie", ""),
                p.getString("registered-klink-egdi", ""),
                cdid, savedAt, true);
        cached = r;
        return r;
    }

    /**
     * 强制丢弃当前设备身份（等价卸载重装）：清空全部持久化特征
     * （device_id/iid/cookie/token + cdid/openudid/clientudid），
     * 下次取流/ensureRegistered 会注册全新身份。日志页「重置身份」按钮与
     * 播放通道「全空 body 自动换新」共用。
     */
    public static void resetIdentity() {
        synchronized (LOCK) {
            cached = null;
            lastFailedAt = 0L;
            lastError = "";
            fallbackDeviceId = null;
            fallbackIid = null;
            Context ctx = appContext;
            if (ctx != null) prefs().edit().clear().apply();
            AppLog.INSTANCE.d("DeviceRegister", "设备身份已重置（下次请求将注册新身份）");
        }
    }

    /** 清空当前身份持久化（供超期/缺 klink_egdi 换新用，不动备用身份池与进程内状态）。 */
    private static void clearIdentity() {
        Context ctx = appContext;
        if (ctx == null) return;
        prefs().edit()
                .remove("registered-device-id").remove("registered-install-id")
                .remove("registered-token").remove("registered-cookie")
                .remove("registered-klink-egdi").remove("registered-time")
                .remove("cdid").remove("openudid").remove("clientudid")
                .apply();
    }

    /** 当前身份的使用时长（毫秒）；未注册或时间未知返回 -1。供日志增强（C10）使用。 */
    public static long identityAgeMs() {
        Context ctx = appContext;
        if (ctx == null) return -1L;
        long t = prefs().getLong("registered-time", 0L);
        if (t <= 0L) return -1L;
        return System.currentTimeMillis() - t;
    }

    private static void save(Result r) {
        long now = System.currentTimeMillis();
        long born = r.bornAt > 0L ? r.bornAt : now;
        save(r, born);
    }

    private static void save(Result r, long bornAt) {
        long born = bornAt > 0L ? bornAt : (r.bornAt > 0L ? r.bornAt : System.currentTimeMillis());
        Result stored = r.bornAt == born ? r
                : new Result(r.deviceId, r.installId, r.deviceToken, r.cookieHeader,
                        r.klinkEgdi, r.cdid, born, r.alreadyRegistered);
        cached = stored;
        Context ctx = appContext;
        if (ctx == null) return;
        SharedPreferences.Editor e = prefs().edit()
                .putString("registered-device-id", stored.deviceId)
                .putString("registered-install-id", stored.installId)
                .putString("registered-token", stored.deviceToken)
                .putString("registered-cookie", stored.cookieHeader)
                .putString("registered-klink-egdi", stored.klinkEgdi)
                .putLong("registered-time", born);
        if (!stored.cdid.isEmpty()) {
            e.putString("registered-cdid", stored.cdid);
            e.putString("cdid", stored.cdid);
        } else {
            e.remove("registered-cdid").remove("cdid");
        }
        e.apply();
    }

    private static SharedPreferences prefs() {
        Context ctx = appContext;
        if (ctx == null) throw new IllegalStateException("DeviceRegister.attach 未调用");
        return ctx.getSharedPreferences("h\u006fnggu\u006f_identity", Context.MODE_PRIVATE);
    }

    /* ==================== 备用身份池（对齐 HGTV 1.3.6.2 的备用设备） ==================== */

    /** 备用身份个数上限（2.1.7.3 扩到 8：轮换时不丢老身份，替换下来的身份循环回填）。 */
    private static final int BACKUP_MAX = 8;

    /** 备用槽的有效期上限仅用于清理空槽；老备用身份实测 48 天仍能出流，不再按 7 天 TTL 丢弃。 */
    private static final long BACKUP_TTL_MS = 365L * 24 * 60 * 60 * 1000;

    /** 某身份被判全空（27 次 200 空体）后的冷却时长：6 小时内不再优先切回它。 */
    private static final long BURN_COOLDOWN_MS = 6L * 60 * 60 * 1000;

    /** 两次预注册之间的最小间隔，避免频繁打注册接口触发风控。 */
    private static final long REFILL_COOLDOWN_MS = 10L * 60 * 1000;

    private static volatile long lastRefillAt = 0L;

    private static final java.util.concurrent.atomic.AtomicBoolean REFILLING =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** 备用身份落盘在独立文件：主身份重置（超期/手动重置）不会连带清空备用。 */
    private static SharedPreferences poolPrefs() {
        Context ctx = appContext;
        if (ctx == null) return null;
        return ctx.getSharedPreferences("h\u006fnggu\u006f_identity_pool", Context.MODE_PRIVATE);
    }

    /** 当前可用的备用身份个数。 */
    public static int backupCount() {
        SharedPreferences p = poolPrefs();
        if (p == null) return 0;
        long now = System.currentTimeMillis();
        int n = 0;
        for (int i = 0; i < BACKUP_MAX; i++) {
            String dev = p.getString(slot(i, "d"), "");
            long t = p.getLong(slot(i, "t"), 0L);
            if (!dev.isEmpty() && t > 0L && now - t <= BACKUP_TTL_MS) n++;
        }
        return n;
    }

    /**
     * 切到已预注册的备用身份（HGTV 的「备用设备」同款）。
     *
     * <p>与 {@link #resetIdentity()} + 注册相比：不用再打注册接口（省 0.3~1s 与一次风控计数），
     * 直接换 device_id/iid/Cookie。成功返回 true；没有可用备用身份返回 false。
     */
    public static boolean switchToBackup() {
        return switchInternal(0L);
    }

    public static boolean switchToAgedBackup(long minAgeMs) {
        return switchInternal(minAgeMs);
    }

    /** 标记某个 did 近期（6h）已被服务端判空，轮换时跳过它。 */
    public static void markBurned(String did) {
        if (did == null || did.isEmpty()) return;
        SharedPreferences p = poolPrefs();
        if (p == null) return;
        synchronized (LOCK) {
            for (int i = 0; i < BACKUP_MAX; i++) {
                if (did.equals(p.getString(slot(i, "d"), ""))) {
                    p.edit().putLong(slot(i, "b"), System.currentTimeMillis()).apply();
                }
            }
        }
    }

    private static boolean isBurned(SharedPreferences p, int i, long now) {
        long b = p.getLong(slot(i, "b"), 0L);
        return b > 0L && now - b < BURN_COOLDOWN_MS;
    }

    /**
     * 轮换身份核心（2.1.7.3）：
     * ① 优先挑未在退避期、年龄达标的备用身份（带 klink 的优先，年龄大的优先）；
     * ② 切走前把**当前身份原封不动放回**腾出来的槽（保留它的 bornAt 年龄、cdid、klink），
     *    池子只换不减 —— 旧实现把老身份删掉导致池子 2→0 永久枯竭；
     * ③ 刚被判全空的旧当前身份在槽里标记 6h 冷却，下一轮不会再被挑回来。
     */
    private static boolean switchInternal(long minAgeMs) {
        synchronized (LOCK) {
            SharedPreferences p = poolPrefs();
            if (p == null) return false;
            long now = System.currentTimeMillis();
            int best = -1;
            boolean bestHasKlink = false;
            long bestAge = -1L;
            for (int i = 0; i < BACKUP_MAX; i++) {
                String dev = p.getString(slot(i, "d"), "");
                String iid = p.getString(slot(i, "i"), "");
                long t = p.getLong(slot(i, "t"), 0L);
                if (dev.isEmpty() || iid.isEmpty()) continue;
                if (t <= 0L) t = now;
                long age = now - t;
                if (age < minAgeMs) continue;
                if (isBurned(p, i, now)) continue;
                boolean hk = !p.getString(slot(i, "k"), "").isEmpty();
                if (best < 0
                        || (hk && !bestHasKlink)
                        || (hk == bestHasKlink && age > bestAge)) {
                    best = i;
                    bestHasKlink = hk;
                    bestAge = age;
                }
            }
            if (best < 0) return false;

            Result cur = load();
            String curDid = cur == null ? "" : cur.deviceId;
            // 找槽里被选中的身份
            String dev = p.getString(slot(best, "d"), "");
            if (dev.equals(curDid)) return false;

            String iid = p.getString(slot(best, "i"), "");
            String cookie = p.getString(slot(best, "c"), "");
            String klink = p.getString(slot(best, "k"), "");
            String slotCdid = p.getString(slot(best, "cd"), "");
            long t = p.getLong(slot(best, "t"), now);
            if (t <= 0L) t = now;

            // 把旧当前身份填回刚腾出来的槽
            SharedPreferences.Editor slotEd = p.edit();
            if (cur != null && !cur.deviceId.equals(dev) && !curDid.isEmpty()) {
                slotEd.putString(slot(best, "d"), cur.deviceId)
                        .putString(slot(best, "i"), cur.installId)
                        .putString(slot(best, "c"), cur.cookieHeader)
                        .putString(slot(best, "k"), cur.klinkEgdi)
                        .putString(slot(best, "cd"), cur.cdid)
                        .putLong(slot(best, "t"), cur.bornAt > 0L ? cur.bornAt : now)
                        .putLong(slot(best, "b"), now); // 旧身份刚空过一轮，冷却 6h
            } else {
                slotEd.remove(slot(best, "d")).remove(slot(best, "i"))
                        .remove(slot(best, "c")).remove(slot(best, "k"))
                        .remove(slot(best, "cd")).remove(slot(best, "t"))
                        .remove(slot(best, "b"));
            }
            slotEd.apply();

            save(new Result(dev, iid, "", cookie, klink, slotCdid, t, true), t);
            AppLog.INSTANCE.d("DeviceRegister", "切到已养熟的备用身份 device_id=" + dev
                    + "（已养 " + ((now - t) / 3600000L) + " 小时，klink=" + (!klink.isEmpty())
                    + "，剩余备用 " + backupCount() + " 个）");
            return true;
        }
    }

    /**
     * 后台补备用身份（不改变当前身份）：池不满、距上次预注册超过 [REFILL_COOLDOWN_MS] 时才动。
     */

    public static void maybeRefillBackupsAsync(final OkHttpClient client) {
        maybeRefillBackupsAsync(client, 1);
    }

    /** 2.1.7.3：一次补多个空位（maxCount 限制单次注册的个数，防一次打太多风控）。 */
    public static void maybeRefillBackupsAsync(final OkHttpClient client, final int maxCount) {
        final int missing = BACKUP_MAX - backupCount();
        if (missing <= 0) return;
        if (System.currentTimeMillis() - lastRefillAt < REFILL_COOLDOWN_MS) return;
        if (!REFILLING.compareAndSet(false, true)) return;
        lastRefillAt = System.currentTimeMillis();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Throwable last = null;
                    int toFill = Math.min(missing, Math.max(1, maxCount));
                    int filled = 0;
                    int hostIdx = 0;
                    for (int round = 0; filled < toFill && round < REGISTER_HOSTS.length * 2; round++) {
                        String host = REGISTER_HOSTS[hostIdx % REGISTER_HOSTS.length];
                        hostIdx++;
                        try {
                            Result r = doRegister(client, host + REGISTER_PATH, true);
                            if (storeBackup(r)) {
                                filled++;
                                AppLog.INSTANCE.d("DeviceRegister", "备用身份已预注册 device_id="
                                        + r.deviceId + "（共 " + backupCount() + " 个）");
                            }
                        } catch (Throwable e) {
                            last = e;
                        }
                        try {
                            Thread.sleep(400L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    if (filled == 0) {
                        AppLog.INSTANCE.d("DeviceRegister", "备用身份预注册失败（忽略）"
                                + (last == null ? "" : "：" + last.getMessage()));
                    }
                } finally {
                    REFILLING.set(false);
                }
            }
        }, "hg-backup-register");
        t.setDaemon(true);
        t.start();
    }

    private static boolean storeBackup(Result r) {
        SharedPreferences p = poolPrefs();
        if (p == null || r == null) return false;
        synchronized (LOCK) {
            for (int i = 0; i < BACKUP_MAX; i++) {
                String existing = p.getString(slot(i, "d"), "");
                if (!existing.isEmpty()) {
                    if (existing.equals(r.deviceId)) return true;
                    continue;
                }
                p.edit()
                        .putString(slot(i, "d"), r.deviceId)
                        .putString(slot(i, "i"), r.installId)
                        .putString(slot(i, "c"), r.cookieHeader)
                        .putString(slot(i, "k"), r.klinkEgdi)
                        .putString(slot(i, "cd"), r.cdid)
                        .putLong(slot(i, "t"), r.bornAt > 0L ? r.bornAt : System.currentTimeMillis())
                        .remove(slot(i, "b"))
                        .apply();
                return true;
            }
        }
        return false;
    }

    private static String slot(int i, String suffix) {
        return "backup" + i + "-" + suffix;
    }

    /** 把本次注册用的 cdid/openudid/clientudid 固化，保证重试时设备特征稳定。 */
    private static void persistClientIds(JSONObject header) {
        try {
            Context ctx = appContext;
            if (ctx == null) return;
            SharedPreferences p = prefs();
            SharedPreferences.Editor e = p.edit();
            if (!p.contains("cdid")) e.putString("cdid", header.getString("cdid"));
            if (!p.contains("openudid")) e.putString("openudid", header.getString("openudid"));
            if (!p.contains("clientudid")) e.putString("clientudid", header.getString("clientudid"));
            e.apply();
        } catch (Throwable ignored) {
        }
    }

    /* ==================== 小工具 ==================== */

    /** Set-Cookie 列表 → Cookie 请求头值（取每条的首个 k=v）。 */
    private static String cookieHeader(Response resp) {
        List<String> setCookies = resp.headers("Set-Cookie");
        if (setCookies.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String sc : setCookies) {
            int cut = sc.indexOf(';');
            String pair = (cut >= 0 ? sc.substring(0, cut) : sc).trim();
            if (pair.isEmpty() || !pair.contains("=")) continue;
            if (sb.length() > 0) sb.append("; ");
            sb.append(pair);
        }
        return sb.toString();
    }

    /** 优先取字符串键；数字键转字符串。服务端两种形态都发。 */
    private static String pickId(JSONObject jo, String strKey, String numKey) {
        String s = jo.optString(strKey, "");
        if (!s.isEmpty()) return s;
        Object v = jo.opt(numKey);
        if (v == null) return "";
        if (v instanceof String) return (String) v;
        return String.valueOf(v);
    }

    private static boolean validId(String s) {
        if (s == null || s.isEmpty()) return false;
        try {
            return Long.parseLong(s.trim()) != 0L;
        } catch (NumberFormatException e) {
            return !s.equals("0"); // 非数字形态但非空，视为有效
        }
    }

    /** 未注册时的进程内随机兜底身份（注册成功后即被覆盖）。 */
    private static String[] fallbackRandom() {
        String dev = fallbackDeviceId;
        String iid = fallbackIid;
        if (dev == null || iid == null) {
            synchronized (DeviceRegister.class) {
                if (fallbackDeviceId == null) fallbackDeviceId = random16();
                if (fallbackIid == null) fallbackIid = random16();
                dev = fallbackDeviceId;
                iid = fallbackIid;
            }
        }
        return new String[]{dev, iid};
    }

    private static String random16() {
        // 16 位数字，首位 1-9
        StringBuilder sb = new StringBuilder(16);
        sb.append(1 + RANDOM.nextInt(9));
        for (int i = 1; i < 16; i++) sb.append(RANDOM.nextInt(10));
        return sb.toString();
    }

    private static String openudid() {
        SharedPreferences p = prefs();
        String v = p.getString("openudid", null);
        if (v != null) return v;
        StringBuilder sb = new StringBuilder(16);
        for (int i = 0; i < 16; i++) sb.append("0123456789abcdef".charAt(RANDOM.nextInt(16)));
        return sb.toString(); // 由 persistClientIds 落盘
    }

    private static String newUuid() {
        return UUID.randomUUID().toString();
    }

    private static long firstInstallTime() {
        try {
            PackageInfo pi = appContext.getPackageManager()
                    .getPackageInfo(appContext.getPackageName(), 0);
            return pi.firstInstallTime;
        } catch (Throwable t) {
            return System.currentTimeMillis();
        }
    }

    /**
     * rom：本机增量版本。
     *
     * <p>Build.VERSION.INCREMENTAL 落空时不再退回固定的 {@code eng.root.20231116.160340}
     * （那是某台样机的私有构建号，冒充它等于继续报假档案），改用本机 Build.DISPLAY。
     */
    private static String rom() {
        try {
            String inc = Build.VERSION.INCREMENTAL;
            if (inc != null && !inc.isEmpty()) return inc;
            return com.houg.tv.net.RealProfile.buildId();
        } catch (Throwable t) {
            return com.houg.tv.net.RealProfile.buildId();
        }
    }

    /** rom_version：本机机型 + {@code release-keys}（{@link com.houg.tv.net.RealProfile#romVersion()}）。 */
    private static String romVersion() {
        return com.houg.tv.net.RealProfile.romVersion();
    }

    private static byte[] gzip(byte[] data) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length / 2 + 64);
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(data);
        }
        return out.toByteArray();
    }

    private static byte[] sha512(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-512").digest(data);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    static byte[] hexDecode(String hex) {
        int n = hex.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static String excerpt(byte[] raw) {
        int n = Math.min(raw.length, 160);
        return new String(raw, 0, n).replaceAll("\\s+", " ");
    }
}
