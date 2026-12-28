package com.dragon.read.app;

@SuppressWarnings({"unused", "WeakerAccess"})
public class App {
    private static volatile android.app.Application sApp;

    public static void setContext(android.app.Application a) {
        if (a != null) sApp = a;
    }

    public static android.app.Application context() {
        android.app.Application a = sApp;
        if (a != null) return a;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            java.lang.reflect.Method m = at.getDeclaredMethod("currentApplication");
            m.setAccessible(true);
            Object r = m.invoke(null);
            if (r instanceof android.app.Application) {
                sApp = (android.app.Application) r;
                return (android.app.Application) r;
            }
        } catch (Throwable ignored) {}
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            java.lang.reflect.Method m = at.getDeclaredMethod("currentActivityThread");
            m.setAccessible(true);
            Object thread = m.invoke(null);
            if (thread != null) {
                java.lang.reflect.Method m2 = at.getDeclaredMethod("getApplication");
                m2.setAccessible(true);
                Object r = m2.invoke(thread);
                if (r instanceof android.app.Application) {
                    sApp = (android.app.Application) r;
                    return (android.app.Application) r;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static android.app.Application inst() { return context(); }
}
