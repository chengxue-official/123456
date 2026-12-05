// PORT4: Call 实现，同时实现 IMetricsCollect（ms.bd.c.f5.c/g 会做 instanceof 判定）。
package com.bytedance.retrofit2;

import com.bytedance.retrofit2.client.Request;
import com.bytedance.retrofit2.intercept.Interceptor;
import com.bytedance.retrofit2.mime.TypedInput;

import java.util.ArrayList;
import java.util.List;

@SuppressWarnings({"unused", "WeakerAccess"})
public class PortCall implements Call<TypedInput>, IMetricsCollect {
    private static final String TAG = "MetasecPort";

    private final Request request;
    private volatile boolean canceled;

    public PortCall(Request request) {
        this.request = request;
    }

    public Request request() {
        return request;
    }

    @Override
    @SuppressWarnings("unchecked")
    public SsResponse<TypedInput> execute() {
        List<Interceptor> interceptors =
                com.bytedance.ttnet.utils.RetrofitUtils.getInterceptorsSnapshot();
        if (interceptors == null) {
            interceptors = new ArrayList<Interceptor>();
        }
        long t0 = System.currentTimeMillis();
        try {
            SsResponse<TypedInput> resp = new PortChain(interceptors, request, 0, this).proceed(request);
            android.util.Log.i(TAG, "[NET] call done " + request.getMethod() + " " + request.getUrl()
                    + " code=" + (resp == null ? "null" : String.valueOf(resp.code()))
                    + " ms=" + (System.currentTimeMillis() - t0)
                    + " interceptors=" + interceptors.size());
            return resp;
        } catch (Throwable t) {
            android.util.Log.e(TAG, "[NET] call FAILED " + request.getMethod() + " " + request.getUrl()
                    + " ms=" + (System.currentTimeMillis() - t0) + " : " + t, t);
            throw new RuntimeException("port-net execute failed: " + t, t);
        }
    }

    @Override
    public void cancel() {
        canceled = true;
    }

    @Override
    public boolean isCanceled() {
        return canceled;
    }

    @Override
    public Call<TypedInput> clone() {
        return new PortCall(request);
    }

    @Override
    public void doCollect() {
        // no-op：官方在此采集 HTTP 指标，本实现不需要
    }
}
