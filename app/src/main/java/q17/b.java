package q17;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import java.util.concurrent.ConcurrentHashMap;

@SuppressWarnings({"unused", "WeakerAccess"})
public final class b {
    /** Official: public static final Lq17/b; a (singleton). Blob does sget-object a then getClass(). Must be non-null. */
    public static q17.b a = new q17.b();

    /** Official: public static String b (cached host package name). */
    public static String b;

    /** Official cache maps: key = pkg + "-" + flags. */
    public static final ConcurrentHashMap<String, PackageInfo> c = new ConcurrentHashMap<>();
    public static final ConcurrentHashMap<String, ApplicationInfo> d = new ConcurrentHashMap<>();
    public static final ConcurrentHashMap<String, Integer> e = new ConcurrentHashMap<>();

    public b() {
    }

    /** Official a(String pkg, int flags, ApplicationInfo ai): caches ApplicationInfo by pkg-flags. */
    public static void a(String p0, int p1, ApplicationInfo p2) {
        if (p0 != null && p2 != null) {
            d.put(p0 + "-" + p1, p2);
        }
    }

    /** Official b(int flags, String pkg, String id1, String id2): caches version int in e (key pkg_id1_id2). */
    public static void b(int p0, String p1, String p2, String p3) {
        if (p1 != null && p2 != null && p3 != null) {
            e.put(p1 + "_" + p2 + "_" + p3, p0);
        }
    }

    /** Official c(int flags, PackageInfo pi, String pkg): caches PackageInfo by pkg-flags. */
    public static void c(int p0, PackageInfo p1, String p2) {
        if (p2 != null && p1 != null) {
            c.put(p2 + "-" + p0, p1);
        }
    }

    /**
     * Official d(int flags, String pkg): reads ApplicationInfo cache (key pkg-flags).
     * p0 = flags, p1 = packageName. Returns null on cache miss (caller falls back to real PM.getApplicationInfo).
     */
    public static ApplicationInfo d(int p0, String p1) {
        if (p1 == null) {
            return null;
        }
        return d.get(p1 + "-" + p0);
    }

    /**
     * Official f(int flags, String pkg): reads PackageInfo cache (key pkg-flags).
     * p0 = flags, p1 = packageName. Returns null on cache miss (caller falls back to real PM.getPackageInfo).
     * Never returns a fake/null-filled PackageInfo: blob dereferences .signatures/.versionCode right after non-null return.
     */
    public static PackageInfo f(int p0, String p1) {
        if (p1 == null) {
            return null;
        }
        return c.get(p1 + "-" + p0);
    }
}
