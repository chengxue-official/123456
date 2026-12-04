package com.houg.tv.sign;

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
}
