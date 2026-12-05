// PORT4: 官方 Interceptor 接口 + 内嵌 Chain 接口（dex 里是 Lcom/bytedance/retrofit2/intercept/Interceptor$Chain;）。
// 用法注意：Chain 必须作为 Interceptor 的嵌套类型声明，否则二进制名虽同名，源码里 `Interceptor.Chain` 不可解析。
package com.bytedance.retrofit2.intercept;

import com.bytedance.retrofit2.Call;
import com.bytedance.retrofit2.SsResponse;
import com.bytedance.retrofit2.client.Request;

@SuppressWarnings({"unused", "WeakerAccess"})
public interface Interceptor {

    SsResponse intercept(Chain chain) throws Exception;

    interface Chain {
        Call call();

        SsResponse proceed(Request request) throws Exception;

        Request request();
    }
}
