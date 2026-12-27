package io.github.phnx28.veilbridge;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Minimal protobuf wire helpers (encode + parse). */
final class Proto {
    private static final int MAX_FIELDS = 16384;
    private static final long MAX_FIELD_NUMBER = 0x1fffffffL;
    private Proto() {}

    static byte[] varint(long v) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            int b = (int) (v & 0x7f);
            v >>>= 7;
            if (v != 0) out.write(b | 0x80);
            else { out.write(b); return out.toByteArray(); }
        }
    }

    static byte[] tag(int field, int wire) {
        return varint(((long) field << 3) | wire);
    }

    static byte[] str(int field, String value) {
        if (value == null) return new byte[0];
        byte[] b = value.getBytes(StandardCharsets.UTF_8);
        byte[] t = tag(field, 2);
        byte[] len = varint(b.length);
        byte[] r = new byte[t.length + len.length + b.length];
        System.arraycopy(t, 0, r, 0, t.length);
        System.arraycopy(len, 0, r, t.length, len.length);
        System.arraycopy(b, 0, r, t.length + len.length, b.length);
        return r;
    }

    static byte[] vint(int field, long value) {
        byte[] t = tag(field, 0);
        byte[] v = varint(value);
        byte[] r = new byte[t.length + v.length];
        System.arraycopy(t, 0, r, 0, t.length);
        System.arraycopy(v, 0, r, t.length, v.length);
        return r;
    }

    static byte[] msg(int field, byte[] payload) {
        byte[] t = tag(field, 2);
        byte[] len = varint(payload.length);
        byte[] r = new byte[t.length + len.length + payload.length];
        System.arraycopy(t, 0, r, 0, t.length);
        System.arraycopy(len, 0, r, t.length, len.length);
        System.arraycopy(payload, 0, r, t.length + len.length, payload.length);
        return r;
    }

    static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] r = new byte[total];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, r, off, p.length);
            off += p.length;
        }
        return r;
    }

    static final class Field {
        final int wire;
        final long num;
        final byte[] bytes;
        Field(int wire, long num, byte[] bytes) { this.wire = wire; this.num = num; this.bytes = bytes; }
    }

    static Map<Integer, List<Field>> parse(byte[] data) throws IllegalArgumentException {
        Map<Integer, List<Field>> out = new HashMap<>();
        int i = 0;
        int n = data.length;
        int fields = 0;
        while (i < n) {
            if (++fields > MAX_FIELDS) throw new IllegalArgumentException("too many protobuf fields");
            long key = 0;
            int shift = 0;
            while (true) {
                if (i >= n) throw new IllegalArgumentException("truncated varint");
                if (shift >= 64) throw new IllegalArgumentException("key varint overflow");
                int b = data[i++] & 0xff;
                if (shift == 63 && (b & 0x7e) != 0) throw new IllegalArgumentException("key varint overflow");
                key |= ((long) (b & 0x7f)) << shift;
                shift += 7;
                if ((b & 0x80) == 0) break;
            }
            long fieldLong = key >>> 3;
            if (fieldLong <= 0 || fieldLong > MAX_FIELD_NUMBER) {
                throw new IllegalArgumentException("bad protobuf field number");
            }
            int field = (int) fieldLong;
            int wire = (int) (key & 7);
            Field f;
            if (wire == 0) {
                long val = 0;
                shift = 0;
                while (true) {
                    if (i >= n) throw new IllegalArgumentException("truncated varint");
                    if (shift >= 64) throw new IllegalArgumentException("varint overflow");
                    int b = data[i++] & 0xff;
                    if (shift == 63 && (b & 0x7e) != 0) throw new IllegalArgumentException("varint overflow");
                    val |= ((long) (b & 0x7f)) << shift;
                    shift += 7;
                    if ((b & 0x80) == 0) break;
                }
                f = new Field(0, val, null);
            } else if (wire == 2) {
                long len = 0;
                shift = 0;
                while (true) {
                    if (i >= n) throw new IllegalArgumentException("truncated length");
                    if (shift >= 64) throw new IllegalArgumentException("varint overflow");
                    int b = data[i++] & 0xff;
                    if (shift == 63 && (b & 0x7e) != 0) throw new IllegalArgumentException("varint overflow");
                    len |= ((long) (b & 0x7f)) << shift;
                    shift += 7;
                    if ((b & 0x80) == 0) break;
                }
                if (len < 0 || len > (long) (n - i)) throw new IllegalArgumentException("bad length");
                byte[] val = new byte[(int) len];
                System.arraycopy(data, i, val, 0, (int) len);
                i += (int) len;
                f = new Field(2, 0, val);
            } else if (wire == 5) {
                byte[] val = new byte[4];
                if (i + 4 > n) throw new IllegalArgumentException("truncated fixed32");
                System.arraycopy(data, i, val, 0, 4);
                i += 4;
                f = new Field(5, 0, val);
            } else if (wire == 1) {
                byte[] val = new byte[8];
                if (i + 8 > n) throw new IllegalArgumentException("truncated fixed64");
                System.arraycopy(data, i, val, 0, 8);
                i += 8;
                f = new Field(1, 0, val);
            } else {
                throw new IllegalArgumentException("unsupported wire type " + wire);
            }
            out.computeIfAbsent(field, k -> new ArrayList<>()).add(f);
        }
        return out;
    }

    static byte[] getBytes(Map<Integer, List<Field>> m, int field) {
        List<Field> l = m.get(field);
        if (l == null) return null;
        for (Field f : l) if (f.wire == 2) return f.bytes;
        return null;
    }

    static long getNum(Map<Integer, List<Field>> m, int field, long def) {
        List<Field> l = m.get(field);
        if (l == null) return def;
        for (Field f : l) if (f.wire == 0) return f.num;
        return def;
    }
}
