package com.dragon.read.app;

import com.dragon.read.app.lifecycle.IAppLifecycleMonitor;

@SuppressWarnings({"unused", "WeakerAccess"})
public class AppLifecycleMonitor {
    private static final IAppLifecycleMonitor INSTANCE = new IAppLifecycleMonitor() {
        @Override public boolean isForeground() { return true; }
    };

    public static IAppLifecycleMonitor getInstance() { return INSTANCE; }
}
