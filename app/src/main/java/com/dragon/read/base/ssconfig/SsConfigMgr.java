package com.dragon.read.base.ssconfig;

@SuppressWarnings({"unused","WeakerAccess"})
public class SsConfigMgr {
    public static java.lang.Object getABValue(java.lang.String p0, java.lang.Object p1) {
        // 与官方 ExperimentManager 默认值语义一致：无实验配置时返回调用方传入的非空默认值
        return p1;
    }

    public static java.lang.Object getABValue(java.lang.String p0, java.lang.Object p1, boolean p2, boolean p3) {
        return p1;
    }
}
