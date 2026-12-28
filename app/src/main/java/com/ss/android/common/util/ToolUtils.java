package com.ss.android.common.util;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Process;
import java.io.BufferedReader;
import java.io.FileReader;
import java.util.List;

@SuppressWarnings({"unused","WeakerAccess"})
public class ToolUtils {
    public static boolean isMainProcess(Context context) {
        try {
            if (context == null) return false;
            String pkg = context.getPackageName();
            String proc = currentProcessName(context);
            if (proc == null || proc.length() == 0) {
                return true;
            }
            if (proc.contains(":")) return false;
            return proc.equals(pkg);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String currentProcessName(Context context) {
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                List<ActivityManager.RunningAppProcessInfo> list = am.getRunningAppProcesses();
                if (list != null) {
                    int pid = Process.myPid();
                    for (ActivityManager.RunningAppProcessInfo info : list) {
                        if (info != null && info.pid == pid && info.processName != null) {
                            return info.processName;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader("/proc/self/cmdline"));
            String s = br.readLine();
            if (s != null) {
                int nul = s.indexOf(0);
                if (nul >= 0) s = s.substring(0, nul);
                s = s.trim();
                if (s.length() > 0) return s;
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) {
                try { br.close(); } catch (Throwable ignored) {}
            }
        }
        return null;
    }
}
