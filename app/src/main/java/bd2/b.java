package bd2;

import java.util.concurrent.ConcurrentHashMap;

@SuppressWarnings({"unused", "WeakerAccess"})
public class b {
    public static final ConcurrentHashMap<String, Boolean> a = new ConcurrentHashMap<>();

    public static String a(String p0) {
        return p0;
    }

    public static void b(String name, bd2.b$a loader) {
        c(name, loader);
    }

    public static void c(String name, bd2.b$a loader) {
        if (name == null) return;
        if (a.putIfAbsent(name, Boolean.TRUE) != null) return;
        try {
            if (loader != null) {
                loader.loadLibrary(name);
            } else {
                System.loadLibrary(name);
            }
        } catch (Throwable t) {
            try {
                System.loadLibrary(name);
            } catch (Throwable ignored) {
            }
        }
    }
}
