// PORT4: 官方 client.Request 为 class；字段用包内可见，供 Request$Builder 共享。
package com.bytedance.retrofit2.client;

import com.bytedance.retrofit2.mime.TypedOutput;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@SuppressWarnings({"unused", "WeakerAccess"})
public class Request {
    String url;
    String method;
    List<Header> headers;
    TypedOutput body;
    okhttp3.RequestBody requestBody;

    public Request(String method, String url, List<Header> headers, TypedOutput body) {
        if (method == null) {
            throw new NullPointerException("Method must not be null.");
        }
        if (url == null) {
            throw new NullPointerException("URL must not be null.");
        }
        this.method = method;
        this.url = url;
        this.headers = headers == null ? Collections.<Header>emptyList()
                : Collections.unmodifiableList(new ArrayList<Header>(headers));
        this.body = body;
        this.requestBody = null;
    }

    public Request(Request$Builder builder) {
        if (builder.method == null) {
            throw new NullPointerException("Method must not be null.");
        }
        if (builder.url == null) {
            throw new NullPointerException("URL must not be null.");
        }
        this.method = builder.method;
        this.url = builder.url;
        this.headers = builder.headers == null ? Collections.<Header>emptyList()
                : Collections.unmodifiableList(new ArrayList<Header>(builder.headers));
        this.body = builder.body;
        this.requestBody = builder.requestBody;
    }

    public Request$Builder newBuilder() {
        return new Request$Builder(this);
    }

    public String getUrl() {
        return url;
    }

    public String getMethod() {
        return method;
    }

    public List<Header> getHeaders() {
        return headers;
    }

    public TypedOutput getBody() {
        return body;
    }

    public okhttp3.RequestBody getRequestBody() {
        return requestBody;
    }

    public String getPath() {
        try {
            String p = java.net.URI.create(url).getPath();
            return p == null ? "" : p;
        } catch (Throwable t) {
            int q = url.indexOf('?');
            return q < 0 ? url : url.substring(0, q);
        }
    }

    public String getHost() {
        try {
            return java.net.URI.create(url).getHost();
        } catch (Throwable t) {
            return null;
        }
    }

    public Header getFirstHeader(String name) {
        if (name == null || headers == null) {
            return null;
        }
        for (Header h : headers) {
            if (name.equalsIgnoreCase(h.getName())) {
                return h;
            }
        }
        return null;
    }

    @Override
    public String toString() {
        return method + " " + url;
    }
}
