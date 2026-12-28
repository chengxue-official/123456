package com.dragon.read.util;

import android.content.Context;
import android.content.SharedPreferences;
import android.webkit.WebSettings;

@SuppressWarnings({"unused","WeakerAccess"})
public class ib {
    public static com.dragon.read.util.ib a = new com.dragon.read.util.ib();
    private static volatile String b;

    public static String b() {
        String s = b;
        if (s != null && s.length() > 0) {
            return s;
        }
        Context ctx = com.dragon.read.app.App.context();
        if (ctx != null) {
            try {
                SharedPreferences sp = ctx.getSharedPreferences("app_global_config", Context.MODE_PRIVATE);
                s = sp.getString("READING_WEB_VIEW_UA", null);
                if (s != null && s.length() > 0) {
                    b = s;
                    return s;
                }
            } catch (Throwable ignored) {
            }
            try {
                s = WebSettings.getDefaultUserAgent(ctx);
                if (s != null && s.length() > 0) {
                    b = s;
                    c(s);
                    return s;
                }
            } catch (Throwable ignored) {
            }
        }
        return "";
    }

    public static void c(String p0) {
        if (p0 == null) {
            return;
        }
        b = p0;
        try {
            Context ctx = com.dragon.read.app.App.context();
            if (ctx != null) {
                ctx.getSharedPreferences("app_global_config", Context.MODE_PRIVATE)
                        .edit().putString("READING_WEB_VIEW_UA", p0).apply();
            }
        } catch (Throwable ignored) {
        }
    }

}
