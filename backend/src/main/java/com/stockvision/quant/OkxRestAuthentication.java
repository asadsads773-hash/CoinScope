package com.stockvision.quant;

import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class OkxRestAuthentication {
    private static final DateTimeFormatter TIMESTAMP = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private final String apiKey;
    private final String secretKey;
    private final String passphrase;

    OkxRestAuthentication(String apiKey, String secretKey, String passphrase) {
        this.apiKey = apiKey == null ? "" : apiKey;
        this.secretKey = secretKey == null ? "" : secretKey;
        this.passphrase = passphrase == null ? "" : passphrase;
    }

    boolean configured() {
        return !apiKey.isBlank() && !secretKey.isBlank() && !passphrase.isBlank();
    }

    String hint() {
        if (apiKey.length() <= 4) return "****";
        return "****" + apiKey.substring(apiKey.length() - 4);
    }

    String credentialVersion() {
        try {
            String material = apiKey + "\u0000" + secretKey + "\u0000" + passphrase;
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    void sign(HttpRequest.Builder request, Instant instant, String method, String path, String body)
            throws GeneralSecurityException {
        String timestamp = TIMESTAMP.format(instant);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = Base64.getEncoder().encodeToString(
                mac.doFinal((timestamp + method + path + body).getBytes(StandardCharsets.UTF_8)));
        request.header("OK-ACCESS-KEY", apiKey).header("OK-ACCESS-PASSPHRASE", passphrase)
                .header("OK-ACCESS-TIMESTAMP", timestamp).header("OK-ACCESS-SIGN", signature);
    }
}
