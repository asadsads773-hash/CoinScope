package com.stockvision.jin10;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 交易侠游客凭据换取。官网前端启动时先 fast-register 建游客账号，再用 md5(密码) 登录拿到
 * gatewayKey；两条请求体都是「小端二进制明文 + int32 密钥尾」的 XOR 混淆格式，响应用同样方式解密。
 */
class Jin10GuestAuth {
    private static final Logger log = LoggerFactory.getLogger(Jin10GuestAuth.class);
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36 Edg/141.0.0.0";

    private final Jin10Properties.Auth properties;
    private final Jin10Properties.Gateway gateway;
    private final HttpClient http;

    Jin10GuestAuth(Jin10Properties properties, HttpClient http) {
        this.properties = properties.getAuth();
        this.gateway = properties.getGateway();
        this.http = http;
    }

    record Credentials(String account, String password, String hardwareId) {
    }

    /** 注册游客账号并立即登录，返回可用于网关鉴权的会话。 */
    Jin10Session bootstrap() {
        return login(register());
    }

    Credentials register() {
        String hardwareId = hardwareId();
        byte[] payload = new Jin10Binary.Writer()
                .i8(0)
                .string("web")
                .string(hardwareId)
                .string(properties.getAppVersion())
                .i32(gateway.getAppVersion())
                .toByteArray();
        Jin10Binary.Reader reader = new Jin10Binary.Reader(post("/fast-register", payload));
        int code = requireCode(reader, "Jin10 guest registration");
        String account = safeString(reader);
        String password = safeString(reader);
        if (account.isBlank() || password.isBlank()) {
            throw new Jin10AuthException(code, "Jin10 guest registration returned empty credentials");
        }
        log.info("Jin10 guest registered: {}", account);
        return new Credentials(account, password, hardwareId);
    }

    Jin10Session login(Credentials credentials) {
        byte[] payload = new Jin10Binary.Writer()
                .i8(7)
                .string(credentials.account())
                .string(md5Hex(credentials.password()))
                .string("web")
                .string(credentials.hardwareId())
                .string(properties.getAppVersion())
                .u8(1)
                .u8(1)
                .u32(0)
                .string("")
                .u8(0)
                .toByteArray();
        Jin10Binary.Reader reader = new Jin10Binary.Reader(post("/login", payload));
        int code = requireCode(reader, "Jin10 login");
        long guestId = reader.remaining() >= 8 ? reader.u32() : 0;
        long userId = reader.remaining() >= 4 ? reader.u32() : 0;
        String gatewayKey = safeString(reader);
        String gatewayIp = safeString(reader);
        int gatewayPort = reader.remaining() >= 2 ? reader.u16() : 0;
        if (gatewayKey.isBlank()) {
            throw new Jin10AuthException(code, "Jin10 login returned an empty gateway key");
        }
        log.info("Jin10 login ok: guestId={} userId={}", guestId, userId);
        return new Jin10Session(gatewayKey, guestId, userId, gatewayIp, gatewayPort,
                credentials.account(), credentials.hardwareId());
    }

    private static int requireCode(Jin10Binary.Reader reader, String what) {
        if (reader.remaining() < 2) {
            throw new Jin10AuthException(-1, what + " returned an empty response");
        }
        int code = reader.i16();
        if (code != 1) {
            String detail = reader.remaining() >= 2 ? safeString(reader) : "";
            throw new Jin10AuthException(code,
                    what + " failed: code " + code + (detail.isBlank() ? "" : " " + detail));
        }
        return code;
    }

    private byte[] post(String path, byte[] payload) {
        int key = ThreadLocalRandom.current().nextInt(1_000_000) + (int) (System.currentTimeMillis() / 1000);
        byte[] body = Jin10Binary.sealLoginRequest(payload, Integer.toString(key));
        HttpRequest request = HttpRequest.newBuilder(URI.create(properties.getBaseUrl() + path))
                .timeout(properties.getTimeout())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Referer", "https://www.tradinghero.com/")
                .header("Origin", "https://www.tradinghero.com")
                .header("User-Agent", USER_AGENT)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        try {
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw new Jin10AuthException(-1, "Jin10 auth HTTP " + response.statusCode());
            }
            return Jin10Binary.openLoginResponse(response.body());
        } catch (IOException exception) {
            throw new Jin10AuthException(-1, "Jin10 auth request failed: " + exception.getMessage());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new Jin10AuthException(-1, "Jin10 auth request interrupted");
        }
    }

    private String hardwareId() {
        String configured = gateway.getHardwareId();
        return configured == null || configured.isBlank() ? UUID.randomUUID().toString() : configured.trim();
    }

    private static String safeString(Jin10Binary.Reader reader) {
        try {
            return reader.string();
        } catch (RuntimeException exception) {
            return "";
        }
    }

    private static String md5Hex(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("MD5").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
