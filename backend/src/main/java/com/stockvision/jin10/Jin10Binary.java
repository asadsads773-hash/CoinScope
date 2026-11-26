package com.stockvision.jin10;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * 交易侠网关/登录接口的小端二进制读写与逐字节 XOR 编解码。
 * 帧格式：定长整数按小端序，字符串为 u16 长度前缀 + UTF-8。
 */
final class Jin10Binary {
    private Jin10Binary() {
    }

    static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream(64);

        Writer u8(int value) {
            out.write(value & 0xFF);
            return this;
        }

        Writer i8(int value) {
            out.write(value & 0xFF);
            return this;
        }

        Writer u16(int value) {
            return raw(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort((short) value).array());
        }

        Writer u32(long value) {
            return raw(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt((int) value).array());
        }

        Writer i32(int value) {
            return u32(value);
        }

        Writer i64(long value) {
            return raw(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array());
        }

        Writer string(String value) {
            byte[] bytes = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
            u16(bytes.length);
            return raw(bytes);
        }

        private Writer raw(byte[] bytes) {
            out.write(bytes, 0, bytes.length);
            return this;
        }

        byte[] toByteArray() {
            return out.toByteArray();
        }
    }

    static final class Reader {
        private final ByteBuffer in;

        Reader(byte[] data) {
            this.in = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        }

        int remaining() {
            return in.remaining();
        }

        int u8() {
            return in.get() & 0xFF;
        }

        int i16() {
            return in.getShort();
        }

        int u16() {
            return in.getShort() & 0xFFFF;
        }

        long u32() {
            return in.getInt() & 0xFFFFFFFFL;
        }

        long i64() {
            return in.getLong();
        }

        String string() {
            int length = u16();
            if (length < 0 || length > in.remaining()) {
                throw new IllegalArgumentException("Invalid string length " + length);
            }
            byte[] bytes = new byte[length];
            in.get(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    /** 以前 4 字节小端 uint32 的十进制字符串作为 XOR 密钥。 */
    static String keyOf(byte[] handshake) {
        if (handshake == null || handshake.length < 4) {
            throw new IllegalArgumentException("Gateway handshake must be 4 bytes");
        }
        long value = ByteBuffer.wrap(handshake).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
        return Long.toString(value);
    }

    static byte[] xor(byte[] data, String key) {
        if (key == null || key.isEmpty()) {
            return data.clone();
        }
        byte[] result = data.clone();
        for (int i = 0; i < result.length; i++) {
            result[i] ^= (byte) (key.charAt(i % key.length()) & 0xFF);
        }
        return result;
    }

    /** 登录接口请求体：明文逐字节 XOR 后再追加 int32 小端密钥。 */
    static byte[] sealLoginRequest(byte[] plain, String key) {
        byte[] sealed = new byte[plain.length + 4];
        System.arraycopy(xor(plain, key), 0, sealed, 0, plain.length);
        ByteBuffer.wrap(sealed, plain.length, 4).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(Integer.parseInt(key));
        return sealed;
    }

    /** 登录接口响应体：末 4 字节为密钥，其余按密钥 XOR 解密。 */
    static byte[] openLoginResponse(byte[] sealed) {
        if (sealed == null || sealed.length < 4) {
            throw new IllegalArgumentException("Login response is too short");
        }
        int key = ByteBuffer.wrap(sealed, sealed.length - 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        byte[] body = new byte[sealed.length - 4];
        System.arraycopy(sealed, 0, body, 0, body.length);
        return xor(body, Integer.toString(key));
    }
}
