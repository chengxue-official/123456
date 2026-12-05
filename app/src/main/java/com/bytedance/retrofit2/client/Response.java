// PORT4: 官方 client.Response 为 final class。
package com.bytedance.retrofit2.client;

import com.bytedance.retrofit2.mime.TypedInput;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@SuppressWarnings({"unused", "WeakerAccess"})
public class Response {
    private final String url;
    private final int status;
    private final String reason;
    private final List<Header> headers;
    private final TypedInput body;
    private Object extraInfo;

    public Response(String url, int status, String reason, List<Header> headers, TypedInput body) {
        this.url = url;
        this.status = status;
        this.reason = reason;
        this.headers = headers == null ? Collections.<Header>emptyList()
                : Collections.unmodifiableList(new ArrayList<Header>(headers));
        this.body = body;
    }

    public String getUrl() {
        return url;
    }

    public int getStatus() {
        return status;
    }

    public String getReason() {
        return reason;
    }

    public List<Header> getHeaders() {
        return headers;
    }

    public TypedInput getBody() {
        return body;
    }

    public Object getExtraInfo() {
        return extraInfo;
    }

    public void setExtraInfo(Object extraInfo) {
        this.extraInfo = extraInfo;
    }

    public boolean isSuccessful() {
        return status >= 200 && status < 300;
    }

    public Header getFirstHeader(String name) {
        for (Header h : headers) {
            if (name.equalsIgnoreCase(h.getName())) {
                return h;
            }
        }
        return null;
    }

    @Override
    public String toString() {
        return "Response{status=" + status + ", reason=" + reason + ", url=" + url + "}";
    }
}
