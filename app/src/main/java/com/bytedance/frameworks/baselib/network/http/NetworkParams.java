package com.bytedance.frameworks.baselib.network.http;

@SuppressWarnings({"unused","WeakerAccess"})
public class NetworkParams {
    private static volatile NetworkParams$b sCallback;

    public static void setAddSecurityFactorProcessCallback(NetworkParams$b p0) {
        sCallback = p0;
    }

    public static NetworkParams$b getAddSecurityFactorProcessCallback() {
        return sCallback;
    }
}
