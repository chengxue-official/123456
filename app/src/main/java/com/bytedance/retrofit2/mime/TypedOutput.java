// PORT4: 官方为 interface（metasec smali 用 invoke-interface）。
package com.bytedance.retrofit2.mime;

@SuppressWarnings({"unused", "WeakerAccess"})
public interface TypedOutput {
    long length();

    java.lang.String mimeType();

    void writeTo(java.io.OutputStream p0) throws java.io.IOException;
}
