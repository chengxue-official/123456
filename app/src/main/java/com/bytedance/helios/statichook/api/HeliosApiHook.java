package com.bytedance.helios.statichook.api;

@SuppressWarnings({"unused", "WeakerAccess"})
public class HeliosApiHook {
    public HeliosApiHook() {}

    public Result preInvoke(int p0, String p1, String p2, Object p3, Object[] p4, String p5, ExtraInfo p6) {
        return new Result(false, null);
    }

    public void postInvoke(int p0, String p1, String p2, Object p3, Object[] p4, Object p5, ExtraInfo p6, boolean p7) {
    }
}
