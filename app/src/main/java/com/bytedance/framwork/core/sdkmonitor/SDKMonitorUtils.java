package com.bytedance.framwork.core.sdkmonitor;

import android.content.Context;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

@SuppressWarnings({"unused","WeakerAccess"})
public class SDKMonitorUtils {
    private static final ConcurrentHashMap<String, SDKMonitor> sInstances = new ConcurrentHashMap<>();

    public static SDKMonitor getInstance(String key) {
        String k = key == null ? "" : key;
        SDKMonitor m = sInstances.get(k);
        if (m == null) {
            SDKMonitor created = new SDKMonitor();
            SDKMonitor prev = sInstances.putIfAbsent(k, created);
            m = prev != null ? prev : created;
        }
        return m;
    }

    public static void initMonitor(Context ctx, String key, org.json.JSONObject config, SDKMonitor$IGetExtendParams params) {
        getInstance(key);
    }

    public static void setConfigUrl(String url, List urls) {
    }

    public static void setDefaultReportUrl(String url, List urls) {
    }
}
