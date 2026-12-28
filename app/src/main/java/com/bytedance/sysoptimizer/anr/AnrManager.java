package com.bytedance.sysoptimizer.anr;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

@SuppressWarnings({"unused","WeakerAccess"})
public class AnrManager {
    private static volatile AnrManager instance;
    private final List<AnrListener> mAnrListeners = new CopyOnWriteArrayList<>();

    private AnrManager() {
    }

    public static AnrManager getInstance() {
        AnrManager r = instance;
        if (r == null) {
            synchronized (AnrManager.class) {
                r = instance;
                if (r == null) {
                    r = new AnrManager();
                    instance = r;
                }
            }
        }
        return r;
    }

    public void registerListener(AnrListener p0) {
        if (p0 != null && !mAnrListeners.contains(p0)) {
            mAnrListeners.add(p0);
        }
    }

    public void unregisterListener(AnrListener p0) {
        if (p0 != null) {
            mAnrListeners.remove(p0);
        }
    }

    // 非静态内部类：javac 编译出的二进制类名恰为 com.bytedance.sysoptimizer.anr.AnrManager$AnrReason，
    // 构造器描述符 (Lcom/bytedance/sysoptimizer/anr/AnrManager;)V 与官方一致。
    public class AnrReason {
        private final Map<Object, Object> mActivityLeakMap = new HashMap<>();
        private int mReason;

        public AnrReason() {
        }

        public Map<Object, Object> getActivityLeakMap() {
            return mActivityLeakMap;
        }

        public int getReason() {
            return mReason;
        }

        public void setReason(int mReason) {
            this.mReason = mReason;
        }
    }
}
