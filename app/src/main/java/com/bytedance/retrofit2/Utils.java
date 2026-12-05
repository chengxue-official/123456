// PORT4: 官方 Utils.convert(okhttp3.RequestBody) -> TypedOutput（metasec l2$a 会调用）。
package com.bytedance.retrofit2;

import com.bytedance.retrofit2.mime.TypedOutput;

@SuppressWarnings({"unused", "WeakerAccess"})
public class Utils {
    public static TypedOutput convert(final okhttp3.RequestBody requestBody) {
        if (requestBody == null) {
            return null;
        }
        return new TypedOutput() {
            @Override
            public long length() {
                try {
                    return requestBody.contentLength();
                } catch (Throwable t) {
                    return -1L;
                }
            }

            @Override
            public String mimeType() {
                return requestBody.contentType() == null ? "" : requestBody.contentType().toString();
            }

            @Override
            public void writeTo(java.io.OutputStream out) throws java.io.IOException {
                okio.BufferedSink sink = okio.Okio.buffer(okio.Okio.sink(out));
                requestBody.writeTo(sink);
                sink.flush();
            }
        };
    }
}
