package com.houg.tv.sign.metasec;

import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * X-Medusa tag10 修复器（纯 Java / Android 兼容，仅依赖 javax.crypto 同级标准库、
 * java.security.MessageDigest 与 android.util.Base64/Log，无第三方依赖）。
 *
 * 原理（对照 Python exact_medusa.py / medusa_decrypt.py / medusa_encrypt.py）：
 * 1. X-Medusa 外层不是 AES，而是自定义 SPN（4 组 profile，khronos&3 选择，
 *    密钥由常量 K32 的 MD5 与 scalar 派生，CBC IV=MD5_K_HI）+ STEGO 位隐写。
 * 2. 解密还原出 f014u（去隐写后的 f014）与 TLV 明文；TLV 顶层 tag 10 是
 *    wire type 2 (length-delimited, key=0x52) 的 8 字节值，并非 varint。
 * 3. 将 tag10[1] 清 bit0（val[1] & 0xFE），tail8 = reverse(tag10) 同步更新。
 * 4. tag13 本身无需改动；head9 中 i58 = ((sm3(query)[0]&63)<<14)|0x18000001|((tag13[0]&63)<<8)。
 *    传入 requestUrl 时按 query 重算 i58（与官方/encrypt_exact 一致）；
 *    不传 URL 时保留原 head9/i58（同 URL 场景字节完全等价）。
 * 5. 重走 fwdRotate(SM3) + fwdChecksum 校验和链 + n9 XOR + SPN CBC + 隐写回填，
 *    保持 khronos / i37 / jarr2 / 其它所有 TLV tag 原值不变。
 */
public final class MedusaFixer {
    private static final String TAG = "MedusaFixer";

    private MedusaFixer() {}

    /** 无 URL 入口：保留原 head9/i58，只修 tag10 byte1 bit0。任何异常返回原串。 */
    public static String fixTag10(String xMedusaBase64) {
        return fixMedusaTag10(xMedusaBase64, null);
    }

    /**
     * 带 URL 入口：按 requestUrl 的 query 与 tag13 重算 head9 中的 i58 后重加密。
     * @param xMedusaBase64 原始 X-Medusa 头（标准 base64）
     * @param requestUrl    完整请求 URL（含 ?query），可为 null
     * @return 修复后的标准 base64（NO_WRAP）；任何异常或非法输入返回原始 xMedusaBase64
     */
    public static String fixMedusaTag10(String xMedusaBase64, String requestUrl) {
        try {
            if (xMedusaBase64 == null || xMedusaBase64.isEmpty()) return xMedusaBase64;
            byte[] raw = Base64.decode(xMedusaBase64.trim(), Base64.NO_WRAP);
            byte[] out = process(raw, requestUrl);
            if (out == null) return xMedusaBase64;
            return Base64.encodeToString(out, Base64.NO_WRAP);
        } catch (Throwable t) {
            try {
                Log.w(TAG, "fixMedusaTag10 failed, fallback to original: " + t);
            } catch (Throwable ignore) {
                // 极端环境下 Log 也不可用时保证绝不抛出
            }
            return xMedusaBase64;
        }
    }

    private static byte[] process(byte[] raw, String requestUrl) {
        if (raw == null || raw.length < 128) return null;
        byte[] head24 = Arrays.copyOfRange(raw, 0, 24);
        int khronos = (int) (le32(raw, 0) ^ 5L);
        int profileIdx = khronos & 3;

        int i37lo = (raw[20] & 0xff) | ((raw[21] & 0xff) << 8);
        byte[] f014s = Arrays.copyOfRange(raw, 25, raw.length);
        int n = f014s.length;
        if (n < 32 + 8 + 9 + 2) return null;
        int i37hi = (f014s[n - 2] & 0xff) | ((f014s[n - 1] & 0xff) << 8);
        int i37 = i37lo | (i37hi << 16);

        // 1. 提取隐写 cipher 并 SPN 解密得 31B ba
        byte[] cipher = extractStego31(f014s);
        cipher[31] = raw[24];
        byte[] plain = spnDecrypt(cipher, profileIdx);
        if ((plain[31] & 0xff) != 1) return null;
        byte[] ba = Arrays.copyOf(plain, 31);

        // 2. 用 ba 覆盖 f014 隐写位 -> f014u
        byte[] f014u = f014s.clone();
        writeStegoBits(f014u, ba);

        byte[] head9 = Arrays.copyOfRange(f014u, 0, 9);
        byte[] n9 = n9Of(i37);

        // 3. XOR 解码并去尾 8B -> arr，再逆校验和/逆旋转
        byte[] tlv = decryptTlvFromParts(f014u, n9, i37);

        // 4. 解析顶层 TLV，定位 tag 10 (wire=2, len=8)
        FieldScan scan = scanTag10(tlv);
        if (!scan.found) return null;
        byte[] t10 = Arrays.copyOfRange(tlv, scan.valStart, scan.valStart + 8);
        if ((t10[1] & 1) == 0) {
            // bit0 已经为 0：无需重加密，直接返回原输入字符串（幂等且 100% 字节不变）
            return null;
        }
        byte[] t10Fix = t10.clone();
        t10Fix[1] = (byte) ((t10Fix[1] & 0xff) & 0xFE);

        byte[] newTlv = rebuildWithTag10(tlv, scan, t10Fix);

        // tag13[0] 用于 i58 低位
        Integer tag13b0 = findTag13FirstByte(tlv);
        if (requestUrl != null && tag13b0 != null) {
            byte[] qb = extractQueryBytes(requestUrl);
            if (qb != null) {
                byte[] sm3q = sm3(qb);
                int i58 = (((sm3q[0] & 0xff) & 63) << 14) | 0x18000001 | ((tag13b0 & 63) << 8);
                writeLe32(head9, 5, i58);
            }
        }

        // 5. 正向重加密（与 EM.encrypt_exact 对齐，head24 复用原字节）
        byte[] out = encryptExact(newTlv, i37, khronos, head9, head24);
        // 自检：若未改任何字节（原本 bit0 已为 0）应保持完全字节一致
        return out;
    }

    private static byte[] decryptTlvFromParts(byte[] f014u, byte[] n9, int i37) {
        int n = f014u.length;
        int decLen = (n - 2) - 9;
        if (decLen < 16) throw new IllegalArgumentException("f014 too short");
        byte[] dec = new byte[decLen];
        for (int i = 0; i < decLen; i++) {
            dec[i] = (byte) ((f014u[9 + i] & 0xff) ^ (n9[3 - (i & 3)] & 0xff));
        }
        int nArr = decLen - 8;
        byte[] arr = new byte[nArr];
        for (int i = 0; i < nArr; i++) arr[i] = dec[nArr - 1 - i];
        return invRotate(invChecksum(arr), i37);
    }

    /** 仅供测试桥调用：返回给定 raw X-Medusa 解密出的 TLV 明文。 */
    private static byte[] decryptTlvInternal(byte[] raw) {
        int khronos = (int) (le32(raw, 0) ^ 5L);
        int i37lo = (raw[20] & 0xff) | ((raw[21] & 0xff) << 8);
        byte[] f014s = Arrays.copyOfRange(raw, 25, raw.length);
        int i37hi = (f014s[f014s.length - 2] & 0xff) | ((f014s[f014s.length - 1] & 0xff) << 8);
        int i37 = i37lo | (i37hi << 16);
        byte[] cipher = extractStego31(f014s);
        cipher[31] = raw[24];
        byte[] plain = spnDecrypt(cipher, khronos & 3);
        byte[] f014u = f014s.clone();
        writeStegoBits(f014u, Arrays.copyOf(plain, 31));
        return decryptTlvFromParts(f014u, n9Of(i37), i37);
    }

    private static byte[] encryptExact(byte[] tlv, int i37, int khronos,
                                       byte[] head9, byte[] head24) {
        FieldScan sc = scanTag10(tlv);
        if (!sc.found) throw new IllegalStateException("tag10 missing after patch");
        byte[] tail8 = new byte[8];
        for (int i = 0; i < 8; i++) tail8[i] = tlv[sc.valStart + (7 - i)];

        byte[] R = fwdRotate(tlv, i37);
        byte[] arr = fwdChecksum(R);
        byte[] n9 = n9Of(i37);
        int n = arr.length;
        byte[] dec = new byte[n + 8];
        for (int i = 0; i < n; i++) dec[i] = arr[n - 1 - i];
        System.arraycopy(tail8, 0, dec, n, 8);
        byte[] enc = new byte[dec.length];
        for (int i = 0; i < dec.length; i++) {
            enc[i] = (byte) ((dec[i] & 0xff) ^ (n9[3 - (i & 3)] & 0xff));
        }
        byte[] f014 = new byte[9 + enc.length + 2];
        System.arraycopy(head9, 0, f014, 0, 9);
        System.arraycopy(enc, 0, f014, 9, enc.length);
        f014[f014.length - 2] = (byte) ((i37 >>> 16) & 0xff);
        f014[f014.length - 1] = (byte) ((i37 >>> 24) & 0xff);

        byte[] ba = sampleBa(f014);
        byte[] plain = new byte[32];
        System.arraycopy(ba, 0, plain, 0, 31);
        plain[31] = 1;
        byte[] cipher = spnEncrypt(plain, khronos & 3);
        writeStegoBits(f014, cipher);

        byte[] out = new byte[24 + 1 + f014.length];
        System.arraycopy(head24, 0, out, 0, 24);
        out[24] = cipher[31];
        System.arraycopy(f014, 0, out, 25, f014.length);
        return out;
    }

    // ---------------------------------------------------------------- TLV

    private static final class FieldSpan {
        int fn, wire, start, end, valStart, valLen;
    }

    private static final class FieldScan {
        boolean found;
        int valStart;
        FieldSpan[] spans;
    }

    private static long readVarint(byte[] b, int[] pos) {
        long v = 0;
        int p = pos[0];
        for (int i = 0; i < 10; i++) {
            if (p >= b.length) throw new IllegalArgumentException("truncated varint");
            int x = b[p++] & 0xff;
            if (i < 9) {
                v |= ((long) (x & 0x7f)) << (i * 7);
            } else {
                if ((x & 0x80) != 0 || (x & 0x7e) != 0) {
                    throw new IllegalArgumentException("varint overflow");
                }
                v |= ((long) (x & 1)) << 63;
            }
            if ((x & 0x80) == 0) {
                pos[0] = p;
                return v;
            }
        }
        throw new IllegalArgumentException("varint too long");
    }

    private static byte[] writeVarint(long v) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(10);
        long x = v;
        while ((x & ~0x7FL) != 0L) {
            out.write(((int) x & 0x7f) | 0x80);
            x >>>= 7;
        }
        out.write((int) x & 0xff);
        return out.toByteArray();
    }

    private static FieldSpan[] parseAll(byte[] tlv) {
        java.util.List<FieldSpan> list = new java.util.ArrayList<>();
        int[] pos = {0};
        while (pos[0] < tlv.length) {
            FieldSpan fs = new FieldSpan();
            fs.start = pos[0];
            long key = readVarint(tlv, pos);
            fs.fn = (int) (key >>> 3);
            fs.wire = (int) (key & 7);
            switch (fs.wire) {
                case 0:
                    fs.valStart = pos[0];
                    long vv = readVarint(tlv, pos);
                    fs.valLen = pos[0] - fs.valStart;
                    break;
                case 2: {
                    long ln = readVarint(tlv, pos);
                    if (ln < 0 || ln > tlv.length - pos[0]) {
                        throw new IllegalArgumentException("bad w2 len");
                    }
                    fs.valStart = pos[0];
                    fs.valLen = (int) ln;
                    pos[0] += fs.valLen;
                    break;
                }
                case 1:
                    fs.valStart = pos[0];
                    fs.valLen = 8;
                    pos[0] += 8;
                    if (pos[0] > tlv.length) throw new IllegalArgumentException("truncated fixed64");
                    break;
                case 5:
                    fs.valStart = pos[0];
                    fs.valLen = 4;
                    pos[0] += 4;
                    if (pos[0] > tlv.length) throw new IllegalArgumentException("truncated fixed32");
                    break;
                default:
                    throw new IllegalArgumentException("unsupported wire=" + fs.wire);
            }
            fs.end = pos[0];
            list.add(fs);
        }
        return list.toArray(new FieldSpan[0]);
    }

    private static FieldScan scanTag10(byte[] tlv) {
        FieldScan sc = new FieldScan();
        FieldSpan[] all = parseAll(tlv);
        sc.spans = all;
        for (FieldSpan fs : all) {
            if (fs.fn == 10 && fs.wire == 2 && fs.valLen == 8) {
                sc.found = true;
                sc.valStart = fs.valStart;
                break;
            }
        }
        return sc;
    }

    /** 与 EM.set_top_fields 一致：第一个 tag10 原位替换，重复 tag10 丢弃，其它字段原字节保留。 */
    private static byte[] rebuildWithTag10(byte[] tlv, FieldScan sc, byte[] t10Fix) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(tlv.length + 4);
        byte[] head = writeVarint((10 << 3) | 2);
        byte[] ln = writeVarint(t10Fix.length);
        boolean emitted = false;
        for (FieldSpan fs : sc.spans) {
            if (fs.fn == 10) {
                if (!emitted) {
                    out.write(head, 0, head.length);
                    out.write(ln, 0, ln.length);
                    out.write(t10Fix, 0, t10Fix.length);
                    emitted = true;
                }
            } else {
                out.write(tlv, fs.start, fs.end - fs.start);
            }
        }
        return out.toByteArray();
    }

    private static Integer findTag13FirstByte(byte[] tlv) {
        for (FieldSpan fs : parseAll(tlv)) {
            if (fs.fn == 13 && fs.wire == 2 && fs.valLen >= 1) {
                return tlv[fs.valStart] & 0xff;
            }
        }
        return null;
    }

    private static byte[] extractQueryBytes(String url) {
        int q = url.indexOf('?');
        if (q < 0) return null;
        return url.substring(q + 1).getBytes(StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------- 混淆/校验和

    private static byte[] fwdRotate(byte[] tlv, int i37) {
        int n = tlv.length;
        ByteArrayOutputStream kin = new ByteArrayOutputStream(68);
        kin.write(K32, 0, K32.length);
        byte[] le = le32b(i37);
        kin.write(le, 0, 4);
        kin.write(K32, 0, K32.length);
        byte[] sm3K = sm3(kin.toByteArray());
        byte[] R = new byte[n];
        for (int i = 0; i < n; i++) {
            int k = (i * 4) & 28;
            int i41 = sm3K[k] & 0xff;
            int i42 = sm3K[k + 1] & 0xff;
            int t = tlv[i] & 0xff;
            int rot4 = ((t >> 4) | (t << 4)) & 0xff;
            int i44 = (((rot4 + i41) & 0xff) ^ 0xff ^ i42) & 0xff;
            int rot3 = ((i44 << 3) | (i44 >> 5)) & 0xff;
            int aval = (rot3 + i42) & 0xff;
            R[(n - i) - 1] = (byte) ((aval ^ 0xff ^ i41) & 0xff);
        }
        return R;
    }

    private static byte[] invRotate(byte[] R, int i37) {
        int n = R.length;
        ByteArrayOutputStream kin = new ByteArrayOutputStream(68);
        kin.write(K32, 0, K32.length);
        byte[] le = le32b(i37);
        kin.write(le, 0, 4);
        kin.write(K32, 0, K32.length);
        byte[] sm3K = sm3(kin.toByteArray());
        byte[] tlv = new byte[n];
        for (int i = 0; i < n; i++) {
            int k = (i * 4) & 28;
            int i41 = sm3K[k] & 0xff;
            int i42 = sm3K[k + 1] & 0xff;
            int out = R[(n - i) - 1] & 0xff;
            int aval = ((out ^ 0xff) ^ i41) & 0xff;
            int rot3 = (aval - i42) & 0xff;
            int i44 = ((rot3 >> 3) | (rot3 << 5)) & 0xff;
            int rot4 = (((i44 ^ 0xff) ^ i42) - i41) & 0xff;
            int i43 = ((rot4 >> 4) | (rot4 << 4)) & 0xff;
            tlv[i] = (byte) i43;
        }
        return tlv;
    }

    private static byte[] fwdChecksum(byte[] R) {
        int n = R.length;
        int e0 = (R[n - 1] & 0xff) ^ (R[n - 2] & 0xff);
        int x0r = R[0] & 0xff;
        int c3 = (x0r + (e0 ^ 0xff)) & 0xff;
        byte[] arr = new byte[n];
        int a1 = ((R[1] & 0xff) + ((c3 ^ (R[n - 1] & 0xff)) ^ 254)) & 0xff;
        arr[1] = (byte) a1;
        arr[2] = (byte) (((R[2] & 0xff) + (((e0 - x0r) & 0xff) ^ rotl3(a1) ^ 2)) & 0xff);
        for (int k = 3; k < n - 1; k++) {
            arr[k] = (byte) ((R[k] & 0xff) + (rotl3(arr[k - 1] & 0xff)
                    ^ (arr[k - 2] & 0xff) ^ k ^ 0xff));
        }
        arr[n - 1] = (byte) ((R[n - 1] & 0xff) ^ (arr[n - 2] & 0xff));
        int sum = 0;
        for (int i = 1; i < n; i++) sum += arr[i] & 0xff;
        arr[0] = (byte) (((c3 ^ (arr[1] & 0xff)) + sum) & 0xff);
        return arr;
    }

    private static byte[] invChecksum(byte[] arrIn) {
        byte[] A = arrIn.clone();
        int n = A.length;
        int total = 0;
        for (int i = 1; i < n; i++) total += A[i] & 0xff;
        int x0AfterF2 = ((A[0] & 0xff) - (total & 255)) & 255;
        int x0AfterF1 = x0AfterF2 ^ (A[1] & 0xff);
        int e3 = A[n - 1] & 0xff;
        A[n - 1] = (byte) (e3 ^ (A[n - 2] & 0xff));
        for (int i49 = n - 5; i49 >= 0; i49--) {
            int j2 = i49 + 2, j1 = i49 + 1, j3 = i49 + 3;
            int i50 = A[j2] & 0xff;
            int rotr3 = ((i50 >> 5) | (i50 << 3)) & 255;
            int aval = ((rotr3 ^ (A[j1] & 0xff)) ^ j3) & 255;
            A[j3] = (byte) ((A[j3] - (aval ^ 0xff)) & 255);
        }
        int e0 = (A[n - 1] & 0xff) ^ (A[n - 2] & 0xff);
        int x0Orig = (x0AfterF1 - (e0 ^ 0xff)) & 255;
        int x1Orig = ((A[1] & 0xff) - ((x0AfterF1 ^ (A[n - 1] & 0xff)) ^ 254)) & 255;
        int rt = (((A[1] & 0xff) << 3) | ((A[1] & 0xff) >> 5)) & 255;
        int x2Orig = ((A[2] & 0xff) - ((((e0 - x0Orig) & 255) ^ rt) ^ 2)) & 255;
        A[0] = (byte) x0Orig;
        A[1] = (byte) x1Orig;
        A[2] = (byte) x2Orig;
        return A;
    }

    private static int rotl3(int x) {
        return ((x << 3) | (x >> 5)) & 255;
    }

    private static byte[] n9Of(int i37) {
        int i38 = (i37 >> 16) & 255;
        int inner = ((i38 << 11) | ((i37 >>> 24) & 0xff)) ^ (i38 >> 5);
        return le32b(i38 ^ inner ^ (-1));
    }

    private static long le32(byte[] b, int off) {
        return ((long) b[off] & 0xffL)
                | (((long) b[off + 1] & 0xffL) << 8)
                | (((long) b[off + 2] & 0xffL) << 16)
                | (((long) b[off + 3] & 0xffL) << 24);
    }

    private static byte[] le32b(int v) {
        return new byte[] {(byte) v, (byte) (v >>> 8), (byte) (v >>> 16), (byte) (v >>> 24)};
    }

    private static void writeLe32(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
        b[off + 2] = (byte) (v >>> 16);
        b[off + 3] = (byte) (v >>> 24);
    }

    // ---------------------------------------------------------------- 隐写

    private static byte[] extractStego31(byte[] f014) {
        byte[] out = new byte[31];
        for (int j = 0; j < 31; j++) {
            int val = 0;
            for (int bit = 0; bit < 8; bit++) {
                int p = STEGO0[bit];
                int pos = (p / 8) + j * 8;
                int b = p & 7;
                val |= ((f014[pos] >> b) & 1) << bit;
            }
            out[j] = (byte) val;
        }
        return out;
    }

    private static void writeStegoBits(byte[] f014, byte[] src31) {
        for (int j = 0; j < 31; j++) {
            for (int bit = 0; bit < 8; bit++) {
                int p = STEGO0[bit];
                int pos = (p / 8) + j * 8;
                int b = p & 7;
                int clear = (f014[pos] & 0xff) & ~(1 << b);
                f014[pos] = (byte) (clear | (((src31[j] >> bit) & 1) << b));
            }
        }
    }

    private static byte[] sampleBa(byte[] f014) {
        byte[] out = new byte[31];
        int idx = 0;
        for (int row = 0; row < 8 && idx < 31; row++) {
            int[] st = STEGO[row];
            for (int i64 = 0; i64 < f014.length / 8 && idx < 31; i64++) {
                int val = 0;
                for (int i66 = 0; i66 < 8; i66++) {
                    int p = st[i66];
                    int pos = (p / 8) + i64 * 8;
                    val |= ((f014[pos] >> (p & 7)) & 1) << i66;
                }
                out[idx++] = (byte) val;
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- 自定义 SPN

    private static int[] sboxOf(int p) {
        int[] s = new int[256];
        for (int i = 0; i < 256; i++) {
            s[i] = SBOX_BYTES[p * 256 + i] & 0xff;
        }
        return s;
    }

    private static int[] expandKey(int profileIdx) {
        int scalar = PROFILE_SCALAR[profileIdx];
        int[] S = sboxOf(profileIdx);
        int[] rk = new int[48];
        for (int i = 0; i < 16; i++) {
            rk[i] = ((scalar >>> ((i % 4) * 8)) & 0xff) ^ (MD5_K_LO[i] & 0xff);
        }
        int i80 = 8;
        for (int i81 = 4; i81 < 12; i81++) {
            int i82 = (i81 - 1) * 4;
            int i83 = rk[i82], i84 = rk[i82 + 1], i85 = rk[i82 + 2], i86 = rk[i82 + 3];
            if (i81 % 4 == 0) {
                int i87 = (((scalar >>> (i80 & 24)) & 0xff) ^ S[i84]) & 0xff;
                int n84 = S[i85], n85 = S[i86], n86 = S[i83];
                i84 = n84; i85 = n85; i86 = n86; i83 = i87;
            }
            i80 += 2;
            rk[i82 + 4] = i83 ^ rk[i82 - 12];
            rk[i82 + 5] = i84 ^ rk[i82 - 11];
            rk[i82 + 6] = i85 ^ rk[i82 - 10];
            rk[i82 + 7] = i86 ^ rk[i82 - 9];
        }
        return rk;
    }

    private static void addRoundKey(int[] s, int[] rk, int rnd, int[] bperm) {
        for (int i4 = 0; i4 < 4; i4++) {
            for (int i5 = 0; i5 < 4; i5++) {
                s[i4 * 4 + i5] ^= rk[(rnd + i4) * 4 + bperm[i5]];
            }
        }
    }

    private static int gfMul(int a, int b) {
        int r = 0;
        for (int k = 0; k < 8; k++) {
            if ((b & 1) != 0) r ^= a;
            a = xtime(a);
            b >>= 1;
        }
        return r & 255;
    }

    private static int xtime(int x) {
        return ((x << 1) ^ ((x & 0x80) != 0 ? 0x1b : 0)) & 255;
    }

    private static int[] spnCoreEncryptBlock(byte[] block, int profileIdx) {
        int[] rk = expandKey(profileIdx);
        int[] S = sboxOf(profileIdx);
        int[] bperm = PROFILE_B[profileIdx];
        int[] cperm = PROFILE_C[profileIdx];
        int[] dperm = PROFILE_D[profileIdx];
        int[] s = new int[16];
        for (int i = 0; i < 16; i++) s[i] = block[i] & 0xff;
        addRoundKey(s, rk, 0, bperm);
        for (int rnd = 1; rnd <= 2; rnd++) {
            int[] sub = new int[16];
            for (int i = 0; i < 16; i++) sub[i] = S[s[cperm[i]]];
            s = sub;
            if (rnd == 1) {
                int[] old = s.clone();
                for (int i = 0; i < 16; i++) s[i] = old[(i / 4) * 4 + dperm[i % 4]];
                mixColumns(s, false);
            }
            addRoundKey(s, rk, rnd * 4, bperm);
        }
        for (int r = 0; r < 4; r++) {
            for (int c = 0; c < 4; c++) s[r * 4 + c] ^= rk[(r + 4) * 4 + c];
        }
        int[] out = new int[16];
        System.arraycopy(s, 0, out, 0, 16);
        return out;
    }

    private static byte[] spnEncrypt(byte[] plaintext, int profileIdx) {
        byte[] prev = MD5_K_HI.clone();
        byte[] out = new byte[plaintext.length];
        for (int off = 0; off < plaintext.length; off += 16) {
            byte[] blk = new byte[16];
            for (int i = 0; i < 16; i++) blk[i] = (byte) (plaintext[off + i] ^ prev[i]);
            int[] c = spnCoreEncryptBlock(blk, profileIdx);
            for (int i = 0; i < 16; i++) {
                out[off + i] = (byte) c[i];
                prev[i] = (byte) c[i];
            }
        }
        return out;
    }

    private static byte[] spnDecrypt(byte[] cipher, int profileIdx) {
        int[] rk = expandKey(profileIdx);
        int[] S = sboxOf(profileIdx);
        int[] Sinv = new int[256];
        for (int i = 0; i < 256; i++) Sinv[S[i]] = i;
        int[] bperm = PROFILE_B[profileIdx];
        int[] cperm = PROFILE_C[profileIdx];
        int[] dperm = PROFILE_D[profileIdx];
        byte[] out = new byte[cipher.length];
        byte[] prev = MD5_K_HI.clone();
        for (int off = 0; off < cipher.length; off += 16) {
            int[] s = new int[16];
            for (int i = 0; i < 16; i++) s[i] = cipher[off + i] & 0xff;
            for (int r = 0; r < 4; r++) {
                for (int c = 0; c < 4; c++) s[r * 4 + c] ^= rk[(r + 4) * 4 + c];
            }
            for (int rnd = 2; rnd >= 1; rnd--) {
                addRoundKey(s, rk, rnd * 4, bperm);
                if (rnd == 1) {
                    mixColumns(s, true);
                    int[] old = s.clone();
                    for (int r = 0; r < 4; r++) {
                        for (int c = 0; c < 4; c++) s[r * 4 + dperm[c]] = old[r * 4 + c];
                    }
                }
                int[] tmp = new int[16];
                for (int i = 0; i < 16; i++) tmp[i] = Sinv[s[i]];
                int[] ns = new int[16];
                for (int i = 0; i < 16; i++) ns[cperm[i]] = tmp[i];
                s = ns;
            }
            addRoundKey(s, rk, 0, bperm);
            for (int i = 0; i < 16; i++) {
                out[off + i] = (byte) (s[i] ^ (prev[i] & 0xff));
                prev[i] = cipher[off + i];
            }
        }
        return out;
    }

    private static void mixColumns(int[] s, boolean inverse) {
        int[][] mat = inverse ? MC_MINV : MC_C_MAT;
        for (int col = 0; col < 4; col++) {
            int[] a = new int[4];
            for (int j = 0; j < 4; j++) a[j] = s[col + j * 4];
            for (int i = 0; i < 4; i++) {
                int v = 0;
                for (int j = 0; j < 4; j++) v ^= gfMul(mat[i][j], a[j]);
                s[col + i * 4] = v;
            }
        }
    }

    // ---------------------------------------------------------------- 常量

    private static final byte[] K32 = hex(
            "b23c2a470a20d105dc3f8c4438f8272ed46d6c89ffdcdedd5108698d26e9489d");
    private static final byte[] MD5_K_LO = hex("d4ceeaacf94e63fe4d16cad4aad8aa74");
    private static final byte[] MD5_K_HI = hex("8c40f9208b4ca8c8d75642919f62030a");
    private static final byte[] SBOX_BYTES = hex(
            "53290fe9e51f316f90f74a7e034d3677" +
            "84ab49237cd0135cdc632c322fd3be0e" +
            "2624a417ecd9151a7ff64f60730a87f9" +
            "445ec6ada2f865d22b696c4188f24c0d" +
            "f37b75510b939f6bc2fe6883e68bc8c7" +
            "22181ba0bdb08c9871b50c9a16b46eea" +
            "8eed20ba4b8a14e0fcf1468dbbef05a9" +
            "3e5a9d7dcf06898635c1fd99f5de287a" +
            "80c594daaab19b6279fbd75070cb52eb" +
            "2555c456e39e7839853874e2f0013ac0" +
            "b64742d8ca10e4b79c955de8b843ce4e" +
            "d464a6a72ed508091c92e7b3eedd1e1d" +
            "d12afac321618fa3d65f9167c982f43d" +
            "66a53c6a1997585b346dbf9672ff37cd" +
            "bc073b2dae11453304df00815476b2a1" +
            "3fccdb30b957a8acafe1274002485912" +
            "38922563e36406d37a24100b7902a028" +
            "044e218453c2a399199c9d13dc40c55b" +
            "a67e502273850ebdc1a2e2188b8f2d9e" +
            "3cb909b8c46a2a9f4a6dd93007eafa65" +
            "b7b3a881aa908cc74f0ad76bbbb58617" +
            "c37012ca05a469fd44e62eecf1e4272c" +
            "e860c0ae5eadf99b20d8f0234174006f" +
            "3f110d7657d01645d4eff8f71471cbfe" +
            "1cb2f52648727bf3c9de55153e031b4d" +
            "61757db63dbf7782eeafe9018a889136" +
            "2fb14759ac32bab03b349aeb5a377c51" +
            "56be4c8dfbe13a684bda39cf836697c8" +
            "94545fe0f2491acea9fc6252f4ff1e0f" +
            "e72bd2df6e67a7f635e5bcc6d1a5dd95" +
            "1d89960887a18eb40c785cdb1f80ed42" +
            "299333ab98cdd67f316cd54346585dcc");

    private static final int[] PROFILE_SCALAR = {
            -1145708942, -731673253, -1834617029, -1980194359
    };
    private static final int[][] PROFILE_B = {
            {2, 0, 3, 1}, {1, 3, 2, 0}, {3, 2, 1, 0}, {2, 3, 1, 0}
    };
    private static final int[][] PROFILE_C = {
            {8, 13, 6, 7, 0, 5, 10, 3, 12, 9, 2, 11, 4, 1, 14, 15},
            {4, 9, 2, 11, 12, 1, 6, 7, 8, 5, 14, 3, 0, 13, 10, 15},
            {12, 5, 2, 15, 8, 1, 14, 3, 4, 13, 10, 7, 0, 9, 6, 11},
            {8, 5, 2, 3, 12, 1, 10, 11, 4, 9, 14, 7, 0, 13, 6, 15}
    };
    private static final int[][] PROFILE_D = {
            {2, 0, 3, 1}, {1, 3, 2, 0}, {3, 2, 1, 0}, {2, 3, 1, 0}
    };
    private static final int[][] STEGO = {
            {47, 6, 34, 19, 49, 56, 28, 13}, {40, 7, 35, 20, 50, 57, 29, 14},
            {41, 0, 36, 21, 51, 58, 30, 15}, {42, 1, 37, 22, 52, 59, 31, 8},
            {43, 2, 38, 23, 53, 60, 24, 9}, {44, 3, 39, 16, 54, 61, 25, 10},
            {45, 4, 32, 17, 55, 62, 26, 11}, {46, 5, 33, 18, 48, 63, 27, 12}
    };
    private static final int[] STEGO0 = STEGO[0];
    private static final int[][] MC_C_MAT = {
            {2, 3, 1, 1}, {1, 2, 3, 1}, {1, 1, 2, 3}, {3, 1, 1, 2}
    };
    private static final int[][] MC_MINV = {
            {14, 11, 13, 9}, {9, 14, 11, 13}, {13, 9, 14, 11}, {11, 13, 9, 14}
    };

    private static byte[] hex(String s) {
        int n = s.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) ((Character.digit(s.charAt(2 * i), 16) << 4)
                    | Character.digit(s.charAt(2 * i + 1), 16));
        }
        return out;
    }

    // ---------------------------------------------------------------- SM3（标准国密摘要，纯 Java）

    private static int rotl32(int x, int k) {
        k &= 31;
        return (x << k) | (x >>> (32 - k));
    }

    private static byte[] sm3(byte[] data) {
        int[] v = {0x7380166f, 0x4914b2b9, 0x172442d7, 0xda8a0600,
                0xa96f30bc, 0x163138aa, 0xe38dee4d, 0xb0fb0e4e};
        int bitLenHi = (int) ((data.length & 0xffffffffL) * 8L >> 32);
        int bitLenLo = (int) ((data.length & 0xffffffffL) * 8L);
        byte[] pad = Arrays.copyOf(data, ((data.length + 72) / 64 + 1) * 64);
        // 精确计算 padding 长度：补到 ≡56 (mod 64)
        int totalLen = data.length + 1;
        while ((totalLen % 64) != 56) totalLen++;
        totalLen += 8;
        pad = Arrays.copyOf(data, totalLen);
        pad[data.length] = (byte) 0x80;
        for (int j = 0; j < 4; j++) {
            pad[totalLen - 8 + j] = (byte) (bitLenHi >>> (24 - 8 * j));
            pad[totalLen - 4 + j] = (byte) (bitLenLo >>> (24 - 8 * j));
        }
        int[] w = new int[68];
        int[] wp = new int[64];
        for (int off = 0; off < pad.length; off += 64) {
            for (int i = 0; i < 16; i++) {
                int o = off + i * 4;
                w[i] = ((pad[o] & 0xff) << 24) | ((pad[o + 1] & 0xff) << 16)
                        | ((pad[o + 2] & 0xff) << 8) | (pad[o + 3] & 0xff);
            }
            for (int j = 16; j < 68; j++) {
                int x = w[j - 16] ^ w[j - 9] ^ rotl32(w[j - 3], 15);
                w[j] = (x ^ rotl32(x, 15) ^ rotl32(x, 23)) ^ rotl32(w[j - 13], 7) ^ w[j - 6];
            }
            for (int j = 0; j < 64; j++) wp[j] = w[j] ^ w[j + 4];
            int a = v[0], b = v[1], c = v[2], d = v[3], e = v[4], f = v[5], g = v[6], h = v[7];
            for (int j = 0; j < 64; j++) {
                int t = j < 16 ? 0x79cc4519 : 0x7a879d8a;
                int a12 = rotl32(a, 12);
                int ss1 = rotl32(a12 + e + rotl32(t, j) + 0, 7);
                int ss2 = ss1 ^ a12;
                int ff = j < 16 ? (a ^ b ^ c) : ((a & b) | (a & c) | (b & c));
                int gg = j < 16 ? (e ^ f ^ g) : ((e & f) | (~e & g));
                int tt1 = ff + d + ss2 + wp[j];
                int tt2 = gg + h + ss1 + w[j];
                d = c; c = rotl32(b, 9); b = a; a = tt1;
                h = g; g = rotl32(f, 19); f = e; e = tt2 ^ rotl32(tt2, 9) ^ rotl32(tt2, 17);
            }
            v[0] ^= a; v[1] ^= b; v[2] ^= c; v[3] ^= d;
            v[4] ^= e; v[5] ^= f; v[6] ^= g; v[7] ^= h;
        }
        byte[] out = new byte[32];
        for (int i = 0; i < 8; i++) {
            out[i * 4] = (byte) (v[i] >>> 24);
            out[i * 4 + 1] = (byte) (v[i] >>> 16);
            out[i * 4 + 2] = (byte) (v[i] >>> 8);
            out[i * 4 + 3] = (byte) v[i];
        }
        return out;
    }
}
