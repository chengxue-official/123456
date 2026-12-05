// PORT4: Interceptor.Chain 实现，按注册顺序跑 SDK 自己的拦截器（ms.bd.c.l2$a），末端走 PortHttp。
package com.bytedance.retrofit2;

import com.bytedance.retrofit2.client.Request;
import com.bytedance.retrofit2.intercept.Interceptor;
import com.bytedance.retrofit2.mime.TypedInput;

import java.util.List;

@SuppressWarnings({"unused", "WeakerAccess"})
public class PortChain implements Interceptor.Chain {
    private static final String TAG = "MetasecPort";

    private final List<Interceptor> interceptors;
    private final Request request;
    private final int index;
    private final PortCall call;

    public PortChain(List<Interceptor> interceptors, Request request, int index, PortCall call) {
        this.interceptors = interceptors;
        this.request = request;
        this.index = index;
        this.call = call;
    }

    @Override
    public Request request() {
        return request;
    }

    @Override
    public Call call() {
        return call;
    }

    @Override
    public SsResponse<TypedInput> proceed(Request request) {
        if (request == null) {
            throw new NullPointerException("request == null");
        }
        if (index < interceptors.size()) {
            Interceptor interceptor = interceptors.get(index);
            PortChain next = new PortChain(interceptors, request, index + 1, call);
            android.util.Log.i(TAG, "[NET] interceptor[" + index + "] "
                    + interceptor.getClass().getName() + " <- " + request.getMethod() + " " + request.getUrl());
            try {
                return interceptor.intercept(next);
            } catch (RuntimeException re) {
                throw re;
            } catch (Throwable t) {
                throw new RuntimeException("interceptor " + interceptor.getClass().getName() + " failed: " + t, t);
            }
        }
        return PortHttp.execute(request);
    }
}
