package com.bytedance.frameworks.baselib.network.http.parser;

@SuppressWarnings({"unused","WeakerAccess"})
public class StreamParser {
    public static void safeClose(java.io.Closeable p0) {
        if (p0 != null) {
            try {
                p0.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
