package h37;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import java.util.concurrent.ConcurrentHashMap;

@SuppressWarnings({"unused", "WeakerAccess"})
public final class b {
    public static final b a = new b();
    public static String b;
    public static final ConcurrentHashMap<String, PackageInfo> c = new ConcurrentHashMap<>();
    public static final ConcurrentHashMap<String, ApplicationInfo> d = new ConcurrentHashMap<>();
    public static final ConcurrentHashMap<String, Integer> e = new ConcurrentHashMap<>();

    public b() {
    }

    public static void a(String p0, int p1, ApplicationInfo p2) {
        if (p0 != null && p2 != null) {
            d.put(p0 + "-" + p1, p2);
        }
    }

    public static void b(int p0, String p1, String p2, String p3) {
        if (p1 != null && p2 != null && p3 != null) {
            e.put(p1 + "_" + p2 + "_" + p3, p0);
        }
    }

    public static void c(int p0, PackageInfo p1, String p2) {
        if (p2 != null && p1 != null) {
            c.put(p2 + "-" + p0, p1);
        }
    }

    public static ApplicationInfo d(int p0, String p1) {
        if (p1 == null) {
            return null;
        }
        return d.get(p1 + "-" + p0);
    }

    public static Integer e(String p0, String p1, String p2) {
        if (p0 == null || p1 == null || p2 == null) {
            return null;
        }
        return e.get(p0 + "_" + p1 + "_" + p2);
    }

    public static PackageInfo f(int p0, String p1) {
        if (p1 == null) {
            return null;
        }
        return c.get(p1 + "-" + p0);
    }
}
