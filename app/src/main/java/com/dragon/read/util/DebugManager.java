package com.dragon.read.util;

@SuppressWarnings({"unused","WeakerAccess"})
public class DebugManager {
    private static volatile DebugManager instance;

    public static DebugManager inst() {
        DebugManager r = instance;
        if (r == null) {
            synchronized (DebugManager.class) {
                r = instance;
                if (r == null) {
                    r = new DebugManager();
                    instance = r;
                }
            }
        }
        return r;
    }

    public boolean isComplianceLogEnable() {
        return false;
    }

    public static boolean isDebugBuild() {
        return false;
    }
}
