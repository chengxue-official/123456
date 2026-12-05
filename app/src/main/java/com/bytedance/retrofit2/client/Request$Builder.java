// PORT4: 官方 Request$Builder 为独立 class（metasec smali 直接 new/invoke）。
package com.bytedance.retrofit2.client;

import com.bytedance.retrofit2.mime.TypedOutput;

import java.util.ArrayList;
import java.util.List;

@SuppressWarnings({"unused", "WeakerAccess"})
public class Request$Builder {
    String url;
    String method = "GET";
    List<Header> headers;
    TypedOutput body;
    okhttp3.RequestBody requestBody;

    public Request$Builder() {
    }

    public Request$Builder(Request request) {
        this.url = request.url;
        this.method = request.method;
        this.headers = request.headers == null ? null : new ArrayList<Header>(request.headers);
        this.body = request.body;
        this.requestBody = request.requestBody;
    }

    public Request$Builder url(String url) {
        this.url = url;
        return this;
    }

    public Request$Builder method(String method) {
        this.method = method;
        return this;
    }

    public Request$Builder header(String name, String value) {
        if (headers == null) {
            headers = new ArrayList<Header>();
        }
        headers.add(new Header(name, value));
        return this;
    }

    public Request$Builder post(TypedOutput body) {
        this.method = "POST";
        this.body = body;
        this.requestBody = null;
        return this;
    }

    public Request$Builder get() {
        this.method = "GET";
        this.body = null;
        this.requestBody = null;
        return this;
    }

    public Request build() {
        return new Request(this);
    }
}
