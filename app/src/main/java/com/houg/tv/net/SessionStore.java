package com.houg.tv.net;

import android.content.Context;

import com.houg.tv.util.AppLog;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * 登录态存储：保存扫码登录拿到的全套 cookie。
 *
 * 必须是成套的（sessionid / sessionid_ss / sid_tt / sid_guard / uid_tt /
 * uid_tt_ss / n_mh / passport_csrf_token…）——实测只带 sessionid_ss 会返回
 * error_code 13「会话过期」，带全套才能读到账号信息。
 */
public final class SessionStore {

    private static final String TAG = "SessionStore";
    private static final String FILE = "session_cookie.txt";

    private SessionStore() {
    }

    /** 读 cookie 串（形如 "a=1; b=2"）；未登录返回空串。 */
    public static String cookie(Context ctx) {
        if (ctx == null) return "";
        try {
            File f = new File(ctx.getFilesDir(), FILE);
            if (!f.exists() || f.length() == 0) return "";
            FileInputStream in = new FileInputStream(f);
            byte[] buf = new byte[(int) f.length()];
            int n = in.read(buf);
            in.close();
            return n > 0 ? new String(buf, 0, n, "UTF-8") : "";
        } catch (Throwable t) {
            AppLog.INSTANCE.d(TAG, "读 cookie 失败: " + t);
            return "";
        }
    }

    public static boolean loggedIn(Context ctx) {
        return !cookie(ctx).isEmpty();
    }

    public static void save(Context ctx, String cookie) {
        if (ctx == null || cookie == null) return;
        try {
            FileOutputStream out = new FileOutputStream(new File(ctx.getFilesDir(), FILE));
            out.write(cookie.getBytes("UTF-8"));
            out.close();
        } catch (Throwable t) {
            AppLog.INSTANCE.d(TAG, "写 cookie 失败: " + t);
        }
    }

    public static void clear(Context ctx) {
        if (ctx == null) return;
        try {
            new File(ctx.getFilesDir(), FILE).delete();
        } catch (Throwable ignore) {
        }
    }
}
