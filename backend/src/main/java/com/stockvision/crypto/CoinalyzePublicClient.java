package com.stockvision.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Normal unauthenticated reads of the public statistics page; no challenge or API bypass. */
@Component
public class CoinalyzePublicClient {
    static final String SOURCE_URL = "https://coinalyze.net/category-all/liquidations/";
    static final String REFERENCE_URL = "https://askthetape.com/m/estimated-leverage-ratio/";
    static final int MAX_BODY_BYTES = 1_048_576;
    private final String collectorBase;
    private final String collectorToken;
    private final ObjectMapper mapper = new ObjectMapper();

    public CoinalyzePublicClient() { this("", ""); }

    @Autowired
    public CoinalyzePublicClient(@Value("${PUBLIC_MARKET_SOURCE_URL:}") String collectorBase,
            @Value("${quant.service-token:}") String collectorToken) {
        this.collectorBase = collectorBase == null ? "" : collectorBase.trim().replaceAll("/+$", "");
        this.collectorToken = collectorToken == null ? "" : collectorToken.trim();
    }

    public CoinalyzePublicClient(String collectorBase) { this(collectorBase, ""); }

    public String getLiquidationsPage() {
        return get(SOURCE_URL, "coinalyze-liquidations");
    }

    public String getBitcoinReferencePage() {
        return get(REFERENCE_URL, "askthetape-elr");
    }

    private String get(String url, String sourceName) {
        HttpURLConnection connection = null;
        try {
            boolean collected = !collectorBase.isEmpty();
            String requestUrl = collected ? collectorBase + "/public-market-source/" + sourceName : url;
            connection = (HttpURLConnection) URI.create(requestUrl).toURL().openConnection();
            connection.setConnectTimeout(5_000);
            connection.setReadTimeout(collected ? 15_000 : 8_000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("GET");
            if (collected && !collectorToken.isBlank()) {
                connection.setRequestProperty("X-Quant-Service-Token", collectorToken);
            }
            int status = connection.getResponseCode();
            if (status == 403 || status == 429) throw new IllegalStateException("免费公开来源暂时限制访问，请稍后重试。");
            if (status != 200) throw new IllegalStateException("免费公开来源暂不可用，请稍后重试。");
            String type = connection.getContentType();
            if (type == null || !type.toLowerCase(java.util.Locale.ROOT).contains(collected ? "application/json" : "text/html")) {
                throw new IllegalStateException("免费公开来源没有返回有效统计页面。");
            }
            if (connection.getContentLengthLong() > MAX_BODY_BYTES) throw new IllegalStateException("免费公开来源响应超过允许大小。");
            try (InputStream stream = connection.getInputStream()) {
                String body = readBounded(stream);
                return collected ? collectorHtml(body, sourceName, url, Instant.now()) : body;
            }
        } catch (IOException exception) {
            throw new IllegalStateException("免费公开来源连接失败，请稍后重试。");
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    String collectorHtml(String body, String sourceName, String sourceUrl, Instant now) throws IOException {
        JsonNode value = mapper.readTree(body);
        if (value == null || !value.isObject() || !sourceName.equals(value.path("source").asText())
                || !sourceUrl.equals(value.path("sourceUrl").asText()) || !value.path("html").isTextual()
                || !value.path("observedAt").isTextual()) throw new IOException("Invalid public source result");
        String html = value.path("html").asText();
        if (html.isBlank() || html.getBytes(StandardCharsets.UTF_8).length > MAX_BODY_BYTES) throw new IOException("Response limit exceeded");
        try {
            Instant observed = Instant.parse(value.path("observedAt").asText());
            // The collector deliberately has no cache; a stale envelope cannot become a fresh observation.
            if (observed.isAfter(now.plusSeconds(5)) || observed.isBefore(now.minusSeconds(60)))
                throw new IOException("Stale public source result");
        } catch (java.time.format.DateTimeParseException exception) {
            throw new IOException("Invalid public source observation", exception);
        }
        return html;
    }

    static String readBounded(InputStream stream) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        byte[] buffer = new byte[8_192];
        int count;
        while ((count = stream.read(buffer)) != -1) {
            if (System.nanoTime() > deadline || result.size() + count > MAX_BODY_BYTES) {
                throw new IOException("Response limit exceeded");
            }
            result.write(buffer, 0, count);
        }
        return result.toString(StandardCharsets.UTF_8);
    }
}
