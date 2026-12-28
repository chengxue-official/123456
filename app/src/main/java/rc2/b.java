package rc2;

import java.util.concurrent.ConcurrentHashMap;

@SuppressWarnings({"unused", "WeakerAccess"})
public class b {
    /** Official: public static final ConcurrentHashMap a (loaded so map). */
    public static final ConcurrentHashMap<String, Boolean> a = new ConcurrentHashMap<>();

    /** Official a(String): "libxxx.so" -> "xxx". */
    public static String a(String p0) {
        if (p0 == null) {
            return null;
        }
        String s = p0;
        if (s.startsWith("lib")) {
            s = s.substring(3);
        }
        if (s.endsWith(".so")) {
            s = s.substring(0, s.length() - 3);
        }
        return s;
    }

    /**
     * Official rc2.b.b(String libPathOrName, rc2.b$a loader): loads compressed Zoin so dependencies.
     * HougTime does NOT package Zoin compressed modules / ModuleManager.getDependencyList() is absent.
     * CRITICAL: never return without loading. Load via loader.loadLibrary / System.loadLibrary directly so
     * ms.bd.c.a4 (which only catches UnsatisfiedLinkError and treats rc2.b.b as having loaded the library)
     * never sees a silently skipped loadLibrary.
     */
    public static void b(String p0, rc2.b$a p1) throws Exception {
        if (p0 == null) {
            return;
        }
        String libName = p0;
        if (libName.startsWith("lib") && libName.endsWith(".so")) {
            libName = a(libName);
        } else if (libName.endsWith(".so")) {
            libName = a("lib" + libName);
        }
        if (libName.length() == 0) {
            return;
        }
        synchronized (b.class) {
            if (Boolean.TRUE.equals(a.get(libName))) {
                return;
            }
            try {
                if (p1 != null) {
                    p1.loadLibrary(libName);
                } else {
                    System.loadLibrary(libName);
                }
                a.put(libName, Boolean.TRUE);
            } catch (UnsatisfiedLinkError e) {
                // fallback direct system loader in case custom loader failed; propagate if both fail
                System.loadLibrary(libName);
                a.put(libName, Boolean.TRUE);
            }
        }
    }

    public static void c(String p0, rc2.b$a p1) throws Exception {
        b(p0, p1);
    }
}
