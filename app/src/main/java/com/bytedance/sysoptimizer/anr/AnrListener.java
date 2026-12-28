package com.bytedance.sysoptimizer.anr;

public interface AnrListener {
    void onAnrChange(boolean p0, int p1, AnrManager.AnrReason p2);
}
