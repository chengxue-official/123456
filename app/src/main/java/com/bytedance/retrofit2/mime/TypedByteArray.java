// PORT4: 同时充当 TypedInput（响应体）与 TypedOutput（请求体），与官方实现语义一致。
package com.bytedance.retrofit2.mime;

@SuppressWarnings({"unused", "WeakerAccess"})
public class TypedByteArray implements TypedInput, TypedOutput {
    private final String mimeType;
    private byte[] bytes;
    private final String fakeFileName;

    public TypedByteArray(String mimeType, byte[] bytes, String... names) {
        this.mimeType = (mimeType == null || mimeType.isEmpty()) ? "application/octet-stream" : mimeType;
        if (bytes == null) {
            throw new NullPointerException("bytes null");
        }
        this.bytes = bytes;
        this.fakeFileName = (names != null && names.length > 0) ? names[0] : null;
    }

    public byte[] getBytes() {
        return bytes;
    }

    @Override
    public String mimeType() {
        return mimeType;
    }

    @Override
    public long length() {
        return bytes.length;
    }

    @Override
    public java.io.InputStream in() {
        return new java.io.ByteArrayInputStream(bytes);
    }

    @Override
    public void writeTo(java.io.OutputStream out) throws java.io.IOException {
        out.write(bytes);
    }

    @Override
    public String toString() {
        return "TypedByteArray[length=" + length() + "]";
    }
}
