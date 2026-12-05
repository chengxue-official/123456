// PORT4: 官方为 interface（metasec smali 用 invoke-interface）。
package com.bytedance.retrofit2.mime;

@SuppressWarnings({"unused", "WeakerAccess"})
public interface TypedInput {
    java.io.InputStream in() throws java.io.IOException;

    long length() throws java.io.IOException;

    java.lang.String mimeType();
}
