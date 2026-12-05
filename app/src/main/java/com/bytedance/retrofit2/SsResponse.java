// PORT4: 官方 SsResponse<T> 为 final class（metasec smali 用 invoke-virtual）。
package com.bytedance.retrofit2;

import com.bytedance.retrofit2.client.Header;
import com.bytedance.retrofit2.client.Response;

import java.util.List;

@SuppressWarnings({"unused", "WeakerAccess"})
public class SsResponse<T> {
    private final Response raw;
    private final T body;

    public SsResponse(Response raw) {
        this.raw = raw;
        this.body = null;
    }

    public SsResponse(Response raw, T body) {
        this.raw = raw;
        this.body = body;
    }

    public int code() {
        return raw == null ? -1 : raw.getStatus();
    }

    public List<Header> headers() {
        return raw == null ? null : raw.getHeaders();
    }

    public T body() {
        return body;
    }

    public Response raw() {
        return raw;
    }

    public boolean isSuccessful() {
        int c = code();
        return c >= 200 && c < 300;
    }

    @Override
    public String toString() {
        return "SsResponse{code=" + code() + "}";
    }
}
