// PORT4: 真正发 HTTP 的执行器（OkHttp 3.12.13 承载，App 已有该依赖）。
// 官方对应实现是 client.SsCall/TTNet，这里只实现「一次同步请求」所需最小面。
package com.bytedance.retrofit2;

import android.os.Looper;
import android.util.Log;

import com.bytedance.retrofit2.client.Header;
import com.bytedance.retrofit2.client.Request;
import com.bytedance.retrofit2.client.Response;
import com.bytedance.retrofit2.mime.TypedByteArray;
import com.bytedance.retrofit2.mime.TypedInput;
import com.bytedance.retrofit2.mime.TypedOutput;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;

@SuppressWarnings({"unused", "WeakerAccess"})
public final class PortHttp {
    private static final String TAG = "MetasecPort";
    private static final int PREVIEW = 320;

    private static volatile OkHttpClient sClient;

    private PortHttp() {
    }

    private static OkHttpClient client() {
        if (sClient == null) {
            synchronized (PortHttp.class) {
                if (sClient == null) {
                    sClient = new OkHttpClient.Builder()
                            .connectTimeout(15, TimeUnit.SECONDS)
                            .readTimeout(30, TimeUnit.SECONDS)
                            .writeTimeout(15, TimeUnit.SECONDS)
                            .retryOnConnectionFailure(true)
                            .build();
                }
            }
        }
        return sClient;
    }

    public static SsResponse<TypedInput> execute(final Request request) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            final Object[] out = new Object[2];
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        out[0] = doExecute(request);
                    } catch (Throwable e) {
                        out[1] = e;
                    }
                }
            }, "MetasecPortNet");
            t.start();
            try {
                t.join(60000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            if (out[1] instanceof Throwable) {
                throw new RuntimeException("port-net on main thread failed: " + out[1], (Throwable) out[1]);
            }
            @SuppressWarnings("unchecked")
            SsResponse<TypedInput> r = (SsResponse<TypedInput>) out[0];
            return r;
        }
        return doExecute(request);
    }

    @SuppressWarnings("unchecked")
    private static SsResponse<TypedInput> doExecute(Request request) {
        long t0 = System.currentTimeMillis();
        String method = request.getMethod() == null ? "GET" : request.getMethod().toUpperCase();
        String url = request.getUrl();
        okhttp3.Request.Builder builder = new okhttp3.Request.Builder().url(url);

        List<Header> headers = request.getHeaders();
        StringBuilder names = new StringBuilder();
        if (headers != null) {
            for (Header h : headers) {
                if (h == null || h.getName() == null) {
                    continue;
                }
                try {
                    builder.addHeader(h.getName(), h.getValue() == null ? "" : h.getValue());
                } catch (Throwable ignored) {
                }
                if (names.length() > 0) {
                    names.append(',');
                }
                names.append(h.getName());
            }
        }

        RequestBody body = request.getRequestBody();
        long sentBytes = -1L;
        if (body == null && request.getBody() != null) {
            TypedOutput to = request.getBody();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try {
                to.writeTo(baos);
            } catch (IOException e) {
                throw new RuntimeException("write TypedOutput failed: " + e, e);
            }
            byte[] bytes = baos.toByteArray();
            sentBytes = bytes.length;
            body = RequestBody.create(mediaType(to.mimeType()), bytes);
        } else if (body != null) {
            try {
                sentBytes = body.contentLength();
            } catch (Throwable ignored) {
            }
        }
        if (body == null && !"GET".equals(method) && !"HEAD".equals(method)) {
            body = RequestBody.create(null, new byte[0]);
            sentBytes = 0;
        }

        okhttp3.Call call;
        try {
            builder.method(method, body);
            call = client().newCall(builder.build());
        } catch (Throwable t) {
            Log.e(TAG, "[NET] http build FAILED " + method + " " + url + " : " + t, t);
            throw new RuntimeException("port-net build request failed: " + t, t);
        }

        Log.i(TAG, "[NET] http >> " + method + " " + url + " reqHeaders=" + (headers == null ? 0 : headers.size())
                + " [" + names + "] reqBody=" + sentBytes);

        okhttp3.Response raw = null;
        try {
            raw = call.execute();
            byte[] bytes = raw.body() == null ? new byte[0] : raw.body().bytes();
            String mime = raw.body() == null || raw.body().contentType() == null
                    ? "application/octet-stream" : raw.body().contentType().toString();
            List<Header> respHeaders = new ArrayList<Header>();
            for (String name : raw.headers().names()) {
                for (String value : raw.headers().values(name)) {
                    respHeaders.add(new Header(name, value));
                }
            }
            TypedByteArray typedBody = new TypedByteArray(mime, bytes);
            Response response = new Response(url, raw.code(), raw.message(), respHeaders, typedBody);
            SsResponse<TypedInput> ss = new SsResponse<TypedInput>(response, typedBody);

            String preview = "";
            if (bytes.length > 0 && ("complete".equalsIgnoreCase(raw.header("X-Cache-Status"))
                    || isText(mime) || isJson(bytes))) {
                String s;
                try {
                    s = new String(bytes, 0, Math.min(bytes.length, PREVIEW), "UTF-8");
                } catch (Throwable t) {
                    s = "";
                }
                preview = " body='" + s.replace('\n', ' ').replace('\r', ' ') + "'";
            }
            Log.i(TAG, "[NET] http << " + raw.code() + " " + method + " " + url
                    + " respHeaders=" + respHeaders.size() + " respBody=" + bytes.length
                    + " ms=" + (System.currentTimeMillis() - t0) + preview);
            return ss;
        } catch (Throwable t) {
            Log.e(TAG, "[NET] http << FAILED " + method + " " + url
                    + " ms=" + (System.currentTimeMillis() - t0) + " : " + t, t);
            throw new RuntimeException("port-net http failed: " + t, t);
        } finally {
            if (raw != null) {
                try {
                    raw.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static MediaType mediaType(String mime) {
        if (mime == null || mime.isEmpty()) {
            return null;
        }
        try {
            return MediaType.parse(mime);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isText(String mime) {
        return mime != null && (mime.startsWith("text/") || mime.contains("json") || mime.contains("xml"));
    }

    private static boolean isJson(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return false;
        }
        for (byte b : bytes) {
            if (b == ' ' || b == '\n' || b == '\r' || b == '\t') {
                continue;
            }
            return b == '{' || b == '[';
        }
        return false;
    }
}
