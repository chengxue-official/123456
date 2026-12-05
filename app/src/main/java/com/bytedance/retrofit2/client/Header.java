// PORT4: 官方 client.Header 为 final class，此处按官方形态实现。
package com.bytedance.retrofit2.client;

@SuppressWarnings({"unused", "WeakerAccess"})
public class Header {
    private final String name;
    private final String value;

    public Header(String name, String value) {
        this.name = name;
        this.value = value;
    }

    public String getName() {
        return name;
    }

    public String getValue() {
        return value;
    }

    @Override
    public String toString() {
        return (name == null ? "" : name) + ": " + (value == null ? "" : value);
    }

    @Override
    public int hashCode() {
        int h1 = name == null ? 0 : name.hashCode();
        int h2 = value == null ? 0 : value.hashCode();
        return h1 * 31 + h2;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof Header)) {
            return false;
        }
        Header other = (Header) obj;
        return (name == null ? other.name == null : name.equals(other.name))
                && (value == null ? other.value == null : value.equals(other.value));
    }
}
