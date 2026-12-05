package com.houg.tv.sign;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 播放签名的远程可调参数。
 *
 * <p>背景：服务端会随官方发版收紧签名内部字段（2026-12-04 的 medusa field21
 * configMask 312→369 就是典型）。这类值若写死在代码里，每次都得发一次版；
 * 这里做成运行期可改的持有者，由 {@code EndpointConfig} 解析 endpoints.json 的
 * {@code sign} 段后写入，热更新即可生效。
 *
 * <p>安全边界：只开放少量数值型开关并做范围校验；远端配置缺省或非法时保持
 * 内置默认值，避免一条坏配置把全部用户的签名弄废。
 */
public final class SignConfig {

    /** medusa field21（configMask）内置默认值，对齐 HGTV 1.4.1.4 / 官方新版。 */
    public static final int DEFAULT_FIELD21 = 369;

    private static volatile int field21 = DEFAULT_FIELD21;

    private SignConfig() {
    }

    public static int field21() {
        return field21;
    }

    /**
     * 写入远端下发的 field21。
     *
     * @return true 表示已接受；false 表示值非法，保持旧值
     */
    public static boolean setField21(int value) {
        if (value <= 0 || value > 0x0FFFFFFF) return false;
        field21 = value;
        return true;
    }

    public static void resetToDefaults() {
        field21 = DEFAULT_FIELD21;
    }

    // ===== 自愈（2026-12-05）=====
    //
    // 服务端收紧签名内部字段时，客户端表现是「每次取流都 200 空 body」，
    // 与「身份被判废」的外观完全一样。若只能靠发版修，等于每次收紧都要停服一次。
    // 这里给出可自证的修复路径：以当前值为中心小范围试探，命中非空响应即采纳，
    // 并持久化到本机 prefs（下次冷启动先读它，再被远端 endpoints.json 覆盖）。

    private static final String PREFS = "sign_heal";
    private static final String KEY_FIELD21 = "field21";

    /** 应用级 Context（由 TvApplication 注入），仅供自愈结果落盘使用。 */
    private static volatile Context appCtx;

    public static void attach(Context ctx) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
    }

    /** 单次自愈最多试探的候选数（每个候选 1 次取流请求，避免打爆服务端）。 */
    public static final int HEAL_MAX_PROBES = 40;

    /**
     * 候选序列：先邻域（±1..±16），再历史值与常见位宽对齐值。
     *
     * <p>选择依据：历史上 312→369 只改了低 8 位的一个位段（0x138→0x171），
     * 这类 mask 类字段的相邻取值命中率最高；历史值兜住「服务端回退」的情况。
     */
    public static int[] healCandidates() {
        int base = field21;
        int[] out = new int[HEAL_MAX_PROBES];
        int n = 0;
        for (int d = 1; d <= 16 && n < out.length; d++) {
            out[n++] = base + d;
            if (n < out.length) out[n++] = base - d;
        }
        int[] legacy = {312, 369, 384, 320, 352, 368, 370, 371, 377, 385, 393, 401, 409, 481, 497};
        for (int v : legacy) {
            if (n >= out.length) break;
            out[n++] = v;
        }
        int[] trimmed = new int[n];
        System.arraycopy(out, 0, trimmed, 0, n);
        return trimmed;
    }

    /** 冷启动时恢复上次自愈得到并持久化的值（远端配置随后可再覆盖）。 */
    public static void applyPersisted(Context ctx) {
        if (ctx == null) return;
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            int v = sp.getInt(KEY_FIELD21, 0);
            if (v > 0) setField21(v);
        } catch (Throwable ignore) {
            // 读不到就用默认值，不影响功能
        }
    }

    /** 自愈成功后落盘，供下次冷启动使用。 */
    public static void persist(int value) {
        Context ctx = appCtx;
        if (ctx == null) return;
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putInt(KEY_FIELD21, value).apply();
        } catch (Throwable ignore) {
            // 落盘失败只影响下次冷启动，本次已生效
        }
    }
}
