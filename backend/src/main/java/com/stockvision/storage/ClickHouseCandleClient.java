package com.stockvision.storage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import jakarta.annotation.PostConstruct;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/** HTTP JSONEachRow avoids an extra JDBC driver and preserves Decimal precision. */
@Component
@ConditionalOnProperty(name = "coinscope.storage.enabled", havingValue = "true")
public class ClickHouseCandleClient {
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String url, database, username, password;
    public ClickHouseCandleClient(ObjectMapper mapper,
            @Value("${coinscope.storage.clickhouse.url}") String url,
            @Value("${coinscope.storage.clickhouse.database}") String database,
            @Value("${coinscope.storage.clickhouse.username}") String username,
            @Value("${coinscope.storage.clickhouse.password}") String password) {
        // JSONEachRow Decimal numbers must not pass through a DoubleNode during verification.
        this.mapper = mapper.copy().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        this.url = url; this.database = database; this.username = username; this.password = password;
    }
    @PostConstruct
    public void initialize() throws Exception {
        execute(new ClassPathResource("storage/clickhouse.sql").getContentAsString(StandardCharsets.UTF_8));
    }
    public void insert(List<StoredCandle> rows) {
        StringBuilder body = new StringBuilder("INSERT INTO market_candle_history FORMAT JSONEachRow\n");
        try {
            for (StoredCandle row : rows) body.append(mapper.writeValueAsString(row.json())).append('\n');
        } catch (Exception ex) { throw new IllegalStateException("Cannot encode archive batch", ex); }
        execute(body.toString());
    }
    public List<StoredCandle> read(long instrumentId, int intervalId, Long before, int limit, Long minimum) {
        String query = "SELECT " + StoredCandle.COLUMNS + " FROM market_candle_history FINAL WHERE instrument_id=" + instrumentId
                + " AND interval_id=" + intervalId + " AND price_basis=0"
                + (before == null ? "" : " AND open_time<" + before)
                + (minimum == null ? "" : " AND open_time>=" + minimum)
                + " ORDER BY open_time DESC LIMIT " + limit + " FORMAT JSONEachRow";
        return decode(execute(query));
    }
    public Map<String, StoredCandle> verify(List<StoredCandle> rows) {
        String keys = rows.stream().map(row -> "(" + row.instrumentId() + "," + row.intervalId() + "," + row.priceBasis() + "," + row.openTime() + ")")
                .collect(Collectors.joining(","));
        return decode(execute("SELECT " + StoredCandle.COLUMNS + " FROM market_candle_history FINAL WHERE "
                + "(instrument_id,interval_id,price_basis,open_time) IN (" + keys + ") FORMAT JSONEachRow"))
                .stream().collect(Collectors.toMap(StoredCandle::key, row -> row));
    }
    public long count() { return Long.parseLong(execute("SELECT count() FROM market_candle_history FINAL").trim()); }
    public void ping() { execute("SELECT 1"); }
    private String execute(String sql) {
        try {
            URI uri = URI.create(url + "/?database=" + URLEncoder.encode(database, StandardCharsets.UTF_8));
            HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30))
                    .header("X-ClickHouse-User", username).header("X-ClickHouse-Key", password)
                    .POST(HttpRequest.BodyPublishers.ofString(sql, StandardCharsets.UTF_8)).build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                String reason=response.body().lines().findFirst().orElse("unknown error");
                throw new IllegalStateException("ClickHouse HTTP " + response.statusCode() + ": " + reason.substring(0,Math.min(800,reason.length())));
            }
            return response.body();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt(); throw new IllegalStateException("Archive request interrupted", ex);
        } catch (Exception ex) { throw new IllegalStateException("ClickHouse request failed", ex); }
    }
    private List<StoredCandle> decode(String body) {
        var rows = new ArrayList<StoredCandle>();
        try {
            for (String line : body.split("\n")) if (!line.isBlank()) {
                JsonNode n = mapper.readTree(line);
                rows.add(new StoredCandle(n.path("instrument_id").asLong(), n.path("interval_id").asInt(), n.path("price_basis").asInt(),
                        n.path("open_time").asLong(), decimal(n,"open_price"), decimal(n,"high_price"), decimal(n,"low_price"), decimal(n,"close_price"),
                        decimal(n,"volume"), decimal(n,"quote_volume"), n.path("state").asInt(), n.path("source").asInt(),
                        n.path("received_at").isNull() ? null : n.path("received_at").asLong(), n.path("version").asLong()));
            }
        } catch (Exception ex) { throw new IllegalStateException("Cannot decode archive response", ex); }
        return rows;
    }
    private static BigDecimal decimal(JsonNode n, String field) { return n.path(field).isNull() ? null : new BigDecimal(n.path(field).asText()); }
}
