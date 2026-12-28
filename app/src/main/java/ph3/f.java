package ph3;

/**
 * 749 版隐私弹窗延迟开关判断（对应 747 的 ch3/f.a），官方语义为隐私弹窗延迟优化且用户尚未确认隐私。
 * 返回 false 表示隐私已确认的正常状态，与 ch3/f 一致。
 */
@SuppressWarnings({"unused", "WeakerAccess"})
public class f {
    public static boolean a() {
        return false;
    }
}