// PORT4: 官方 com.bytedance.ttnet.utils.RetrofitUtils 的自有实现。
// metasec 通过它注册 l2$a 拦截器并拿到 Retrofit -> create(TN.class) 发 /sdi/get_token、/ri/report 等。
package com.bytedance.ttnet.utils;

import android.util.Log;

import com.bytedance.retrofit2.Retrofit;
import com.bytedance.retrofit2.intercept.Interceptor;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@SuppressWarnings({"unused", "WeakerAccess"})
public class RetrofitUtils {
    private static final String TAG = "MetasecPort";

    private static final CopyOnWriteArrayList<Interceptor> sInterceptors = new CopyOnWriteArrayList<Interceptor>();
    private static final ConcurrentHashMap<String, Retrofit> sRetrofitCache = new ConcurrentHashMap<String, Retrofit>();

    public static void addInterceptor(Interceptor interceptor) {
        if (interceptor == null) {
            return;
        }
        if (!sInterceptors.contains(interceptor)) {
            sInterceptors.add(interceptor);
            sRetrofitCache.clear();
            Log.i(TAG, "[NET] addInterceptor " + interceptor.getClass().getName()
                    + " total=" + sInterceptors.size());
        }
    }

    public static void removeInterceptor(Interceptor interceptor) {
        if (interceptor == null) {
            return;
        }
        if (sInterceptors.remove(interceptor)) {
            sRetrofitCache.clear();
            Log.i(TAG, "[NET] removeInterceptor " + interceptor.getClass().getName()
                    + " total=" + sInterceptors.size());
        }
    }

    public static List<Interceptor> getInterceptorsSnapshot() {
        return new ArrayList<Interceptor>(sInterceptors);
    }

    public static Retrofit getSsRetrofit(String url) {
        Log.i(TAG, "[NET] getSsRetrofit url=" + url + " interceptors=" + sInterceptors.size());
        if (url == null || url.isEmpty()) {
            return null;
        }
        Retrofit cached = sRetrofitCache.get(url);
        if (cached != null) {
            return cached;
        }
        Retrofit retrofit = new Retrofit(url);
        sRetrofitCache.put(url, retrofit);
        return retrofit;
    }

    public static Retrofit getOkRetrofit(String url) {
        return getSsRetrofit(url);
    }

    public static void clearCache() {
        sRetrofitCache.clear();
    }
}
