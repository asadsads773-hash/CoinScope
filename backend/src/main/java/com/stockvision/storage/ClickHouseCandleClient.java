package com.stockvision.storage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
    private final String endpoint, archiveSession, username, password;
    public ClickHouseCandleClient(ObjectMapper mapper,
            @Value("${coinscope.storage.clickhouse.url}") String url,
            @Value("${coinscope.storage.clickhouse.database}") String database,
            @Value("${coinscope.storage.clickhouse.username}") String username,
            @Value("${coinscope.storage.clickhouse.password}") String password) {
        // JSONEachRow Decimal numbers must not pass through a DoubleNode during verification.
        this.mapper = mapper.copy().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        String encodedDatabase = URLEncoder.encode(database, StandardCharsets.UTF_8);
        this.endpoint = url + "/?database=" + encodedDatabase + "&wait_end_of_query=1";
        // ClickHouse permits only one query per HTTP session. Even if a caller loses its
        // connection, purge cannot start while a previously submitted archive insert is running.
        this.archiveSession = "&session_id=coinscope-candle-archive-" + encodedDatabase;
        this.username = username; this.password = password;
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
        executeWithoutRows(body.toString(), archiveSession + "&async_insert=0&max_execution_time=25");
    }
    public void deleteInstrument(long instrumentId, long throughVersion) {
        String count = "SELECT count() FROM market_candle_history WHERE instrument_id=" + instrumentId;
        if (countForPurge(count) == 0) return;
        // Mutation, not lightweight DELETE: rewrite parts and verify without FINAL or
        // on-the-fly mutations, so even superseded revisions must be gone.
        executeWithoutRows("ALTER TABLE market_candle_history DELETE WHERE instrument_id=" + instrumentId + " AND version<=" + throughVersion,
                archiveSession + "&mutations_sync=2");
        if (countForPurge(count) != 0) {
            throw new IllegalStateException("ClickHouse purge verification failed for instrument " + instrumentId);
        }
    }
    private long countForPurge(String sql) {
        return Long.parseLong(execute(sql, archiveSession + "&apply_mutations_on_fly=0&use_query_cache=0").trim());
    }
    private void executeWithoutRows(String sql, String settings) {
        if (!execute(sql, settings).isBlank()) {
            throw new IllegalStateException("ClickHouse write returned an unexpected response body");
        }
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
    public Set<Long> confirmedTimes(long instrumentId, int intervalId, long start, long end) {
        String query = "SELECT DISTINCT open_time FROM market_candle_history FINAL WHERE instrument_id=" + instrumentId
                + " AND interval_id=" + intervalId + " AND price_basis=0 AND state=2"
                + " AND open_time>=" + start + " AND open_time<" + end + " FORMAT JSONEachRow";
        var result = new HashSet<Long>();
        try {
            for (String line : execute(query).split("\n")) {
                if (!line.isBlank()) result.add(mapper.readTree(line).path("open_time").asLong());
            }
        } catch (IOException exception) {
            throw new IllegalStateException("Cannot decode archive coverage response", exception);
        }
        return result;
    }
    public long count() { return Long.parseLong(execute("SELECT count() FROM market_candle_history FINAL").trim()); }
    public void ping() { execute("SELECT 1"); }
    private String execute(String sql) {
        return execute(sql, "");
    }
    private String execute(String sql, String settings) {
        try {
            URI uri = URI.create(endpoint + settings);
            HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30))
                    .header("X-ClickHouse-User", username).header("X-ClickHouse-Key", password)
                    .POST(HttpRequest.BodyPublishers.ofString(sql, StandardCharsets.UTF_8)).build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200 || response.headers().firstValue("X-ClickHouse-Exception-Code").isPresent()) {
                String reason=response.body().lines().findFirst().orElse("unknown error");
                throw new IllegalStateException("ClickHouse HTTP " + response.statusCode() + ": " + reason.substring(0,Math.min(800,reason.length())));
            }
            return response.body();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt(); throw new IllegalStateException("Archive request interrupted", ex);
        } catch (IOException ex) { throw new IllegalStateException("ClickHouse request failed: " + ex.getMessage(), ex); }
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
