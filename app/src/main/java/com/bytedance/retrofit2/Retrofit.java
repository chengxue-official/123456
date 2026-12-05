// PORT4: 可控 Retrofit 实现。create(Class) 返回动态代理，直接把服务接口方法翻译成
// client.Request（URL / method / Header 列表 / TypedOutput body），交给 PortCall 执行。
// 说明：classes13.dex 里的 TN 接口带 com.bytedance.retrofit2.http.* 注解，但我方工程没有这些
// 注解类（genstubs 未生成），所以这里不依赖注解，而按参数类型 + 方法名推断 HTTP 语义：
//   第 1 个 String 参数 = @Url，List<Header> = @HeaderList，TypedOutput/TypedByteArray = @Body；
//   有 body 视为 POST，否则 GET（TN.p1 有 body / TN.p2 无 body，与官方 @POST/@GET 一致）。
package com.bytedance.retrofit2;

import com.bytedance.retrofit2.client.Header;
import com.bytedance.retrofit2.client.Request;
import com.bytedance.retrofit2.mime.TypedOutput;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;

@SuppressWarnings({"unused", "WeakerAccess"})
public class Retrofit {
    private static final String TAG = "MetasecPort";

    private final String endpoint;

    public Retrofit(String endpoint) {
        this.endpoint = endpoint;
    }

    public String endpoint() {
        return endpoint;
    }

    public String baseUrl() {
        return endpoint;
    }

    @SuppressWarnings("unchecked")
    public <T> T create(final Class<T> service) {
        if (service == null || !service.isInterface()) {
            throw new IllegalArgumentException("API declarations must be interfaces: " + service);
        }
        ClassLoader cl = service.getClassLoader();
        if (cl == null) {
            cl = Thread.currentThread().getContextClassLoader();
        }
        return (T) Proxy.newProxyInstance(cl, new Class<?>[]{service}, new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                String name = method.getName();
                if (method.getDeclaringClass() == Object.class) {
                    if ("toString".equals(name)) {
                        return "RetrofitProxy(" + service.getName() + "@" + endpoint + ")";
                    }
                    if ("hashCode".equals(name)) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(name)) {
                        return proxy == (args == null ? null : args[0]);
                    }
                    return null;
                }
                Request request = buildRequest(name, args);
                android.util.Log.i(TAG, "[NET] proxy " + service.getSimpleName() + "." + name
                        + " -> " + request.getMethod() + " " + request.getUrl()
                        + " headers=" + (request.getHeaders() == null ? 0 : request.getHeaders().size())
                        + " body=" + (request.getBody() == null ? "-" : String.valueOf(request.getBody().length())));
                return new PortCall(request);
            }
        });
    }

    @SuppressWarnings("unchecked")
    private Request buildRequest(String methodName, Object[] args) {
        String url = null;
        List<Header> headers = null;
        TypedOutput body = null;
        if (args != null) {
            for (Object a : args) {
                if (a == null) {
                    continue;
                }
                if (url == null && a instanceof String) {
                    url = (String) a;
                } else if (headers == null && a instanceof List) {
                    headers = (List<Header>) a;
                } else if (a instanceof TypedOutput) {
                    body = (TypedOutput) a;
                }
            }
        }
        if (url == null || url.isEmpty()) {
            url = endpoint;
        }
        String finalUrl = absolute(url);
        String httpMethod = body != null ? "POST" : "GET";
        if ("p2".equals(methodName) && body == null) {
            httpMethod = "GET";
        }
        return new Request(httpMethod, finalUrl, headers, body);
    }

    private String absolute(String url) {
        if (url.regionMatches(true, 0, "http", 0, 4)) {
            return url;
        }
        String base = endpoint == null ? "" : endpoint;
        int schemeEnd = base.indexOf("://");
        if (schemeEnd < 0) {
            return url;
        }
        int pathStart = base.indexOf('/', schemeEnd + 3);
        String origin = pathStart < 0 ? base : base.substring(0, pathStart);
        if (url.startsWith("/")) {
            return origin + url;
        }
        return origin + "/" + url;
    }
}
