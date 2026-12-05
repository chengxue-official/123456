// PORT4: 官方 com.bytedance.retrofit2.Call 为 interface（metasec smali 用 invoke-interface），此处按官方形态实现。
package com.bytedance.retrofit2;

@SuppressWarnings({"unused", "WeakerAccess"})
public interface Call<T> extends Cloneable {
    SsResponse<T> execute();

    void cancel();

    boolean isCanceled();

    Call<T> clone();
}
