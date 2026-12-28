package com.dragon.read.base.ssconfig.settings.template;

@SuppressWarnings({"unused","WeakerAccess"})
public class LaunchOptV589 {
    // 官方 <clinit> 静态初始化，字段类型与签名保持不变
    public static LaunchOptV589$a a = new LaunchOptV589$a();
    public static LaunchOptV589 b = new LaunchOptV589();

    public boolean enableBookMallParamPreCreate;
    public boolean enableWebViewCreateDelay;

    public LaunchOptV589() {
        this(true, true);
    }

    public LaunchOptV589(boolean enableBookMallParamPreCreate, boolean enableWebViewCreateDelay) {
        this.enableBookMallParamPreCreate = enableBookMallParamPreCreate;
        this.enableWebViewCreateDelay = enableWebViewCreateDelay;
    }
}
