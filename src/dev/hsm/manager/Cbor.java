package dev.hsm.manager;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Minimal zero-dependency RFC 8949 CBOR decoder for WebAuthn attestationObject and COSE keys. */
public final class Cbor {
    private static final int MAX_DEPTH = 16;

    public record Decoded(Object value, int endOffset) { }

    private final byte[] data;
    private int pos;

    private Cbor(byte[] data, int pos) {
        this.data = data;
        this.pos = pos;
    }

    public static Object decode(byte[] data) {
        Decoded d = decodeAt(data, 0);
        if (d.endOffset() != data.length) {
            throw new IllegalArgumentException("unexpected trailing CBOR bytes");
        }
        return d.value();
    }

    public static Decoded decodeAt(byte[] data, int offset) {
        if (data == null || offset < 0 || offset >= data.length) {
            throw new IllegalArgumentException("empty CBOR input");
        }
        Cbor c = new Cbor(data, offset);
        Object v = c.read(0);
        return new Decoded(v, c.pos);
    }

    private int u8() {
        if (pos >= data.length) {
            throw new IllegalArgumentException("unexpected end of CBOR");
        }
        return data[pos++] & 0xFF;
    }

    private byte[] slice(int len) {
        if (len < 0 || len > data.length - pos) {
            throw new IllegalArgumentException("CBOR length out of bounds: " + len);
        }
        byte[] out = Arrays.copyOfRange(data, pos, pos + len);
        pos += len;
        return out;
    }

    private long readLen(int ai) {
        if (ai < 24) {
            return ai;
        }
        return switch (ai) {
            case 24 -> u8();
            case 25 -> ((long) u8() << 8) | u8();
            case 26 -> ((long) u8() << 24) | ((long) u8() << 16) | ((long) u8() << 8) | u8();
            case 27 -> {
                long v = 0;
                for (int i = 0; i < 8; i++) {
                    v = (v << 8) | u8();
                }
                if (v < 0) {
                    throw new IllegalArgumentException("CBOR uint64 overflow");
                }
                yield v;
            }
            default -> throw new IllegalArgumentException("unsupported CBOR additional info: " + ai);
        };
    }

    private Object read(int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("CBOR nesting too deep");
        }
        int head = u8();
        int major = (head >>> 5) & 0x07;
        int ai = head & 0x1F;
        return switch (major) {
            case 0 -> readLen(ai);
            case 1 -> -1L - readLen(ai);
            case 2 -> readBytes(ai);
            case 3 -> new String(readBytes(ai), StandardCharsets.UTF_8);
            case 4 -> readArray(ai, depth);
            case 5 -> readMap(ai, depth);
            case 6 -> {
                readLen(ai);
                yield read(depth + 1);
            }
            case 7 -> readSimple(ai);
            default -> throw new IllegalArgumentException("unknown CBOR major type: " + major);
        };
    }

    private byte[] readBytes(int ai) {
        if (ai == 31) {
            List<byte[]> parts = new ArrayList<>();
            int total = 0;
            while (true) {
                int head = u8();
                if (head == 0xFF) {
                    break;
                }
                if (((head >>> 5) & 0x07) != 2 || (head & 0x1F) == 31) {
                    throw new IllegalArgumentException("invalid CBOR indefinite byte chunk");
                }
                int len = toIntLen(readLen(head & 0x1F));
                byte[] chunk = slice(len);
                parts.add(chunk);
                total += chunk.length;
                if (total > data.length) {
                    throw new IllegalArgumentException("CBOR byte chunk overflow");
                }
            }
            byte[] joined = new byte[total];
            int p = 0;
            for (byte[] chunk : parts) {
                System.arraycopy(chunk, 0, joined, p, chunk.length);
                p += chunk.length;
            }
            return joined;
        }
        return slice(toIntLen(readLen(ai)));
    }

    private List<Object> readArray(int ai, int depth) {
        List<Object> list = new ArrayList<>();
        if (ai == 31) {
            while (true) {
                if (pos >= data.length) {
                    throw new IllegalArgumentException("unterminated CBOR array");
                }
                if ((data[pos] & 0xFF) == 0xFF) {
                    pos++;
                    return list;
                }
                list.add(read(depth + 1));
            }
        }
        int n = toIntLen(readLen(ai));
        if (n > data.length - pos) {
            throw new IllegalArgumentException("CBOR array too large");
        }
        for (int i = 0; i < n; i++) {
            list.add(read(depth + 1));
        }
        return list;
    }

    private Map<Object, Object> readMap(int ai, int depth) {
        Map<Object, Object> map = new LinkedHashMap<>();
        if (ai == 31) {
            while (true) {
                if (pos >= data.length) {
                    throw new IllegalArgumentException("unterminated CBOR map");
                }
                if ((data[pos] & 0xFF) == 0xFF) {
                    pos++;
                    return map;
                }
                Object k = read(depth + 1);
                Object v = read(depth + 1);
                map.put(k, v);
            }
        }
        int n = toIntLen(readLen(ai));
        if (n * 2 > data.length - pos) {
            throw new IllegalArgumentException("CBOR map too large");
        }
        for (int i = 0; i < n; i++) {
            Object k = read(depth + 1);
            Object v = read(depth + 1);
            map.put(k, v);
        }
        return map;
    }

    private Object readSimple(int ai) {
        return switch (ai) {
            case 20 -> Boolean.FALSE;
            case 21 -> Boolean.TRUE;
            case 22, 23 -> null;
            case 24 -> (long) u8();
            case 25 -> {
                slice(2);
                yield 0.0d;
            }
            case 26 -> {
                int bits = ((u8() << 24) | (u8() << 16) | (u8() << 8) | u8());
                yield (double) Float.intBitsToFloat(bits);
            }
            case 27 -> {
                long bits = 0;
                for (int i = 0; i < 8; i++) {
                    bits = (bits << 8) | u8();
                }
                yield Double.longBitsToDouble(bits);
            }
            default -> throw new IllegalArgumentException("unsupported CBOR simple value: " + ai);
        };
    }

    private static int toIntLen(long len) {
        if (len < 0 || len > 10_000_000L) {
            throw new IllegalArgumentException("CBOR size out of bounds: " + len);
        }
        return (int) len;
    }
}
