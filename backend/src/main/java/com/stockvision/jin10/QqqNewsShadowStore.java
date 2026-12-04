package com.stockvision.jin10;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.quant.QuantInstruments;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Asynchronous archive and read cache for market news and opening observations. */
@Service
public final class QqqNewsShadowStore {
    private static final Logger LOG = LoggerFactory.getLogger(QqqNewsShadowStore.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter SOURCE_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final List<String> PUBLIC_FIELDS = List.of(
            "name", "country", "time_period", "unit", "actual", "consensus", "previous", "revised");
    private static final Set<String> OBSERVED_BARS = Set.of("15m", "1H", "4H");
    private static final String INSERT = """
            INSERT INTO qqq_news_inbox(kind, external_id, revision, published_ms, received_ms, payload)
            VALUES (?, ?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE received_ms=received_ms
            """;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final boolean enabled;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("qqq-news-archive").factory());
    private final ArrayBlockingQueue<Row> inbox = new ArrayBlockingQueue<>(1024);
    private final AtomicLong dropped = new AtomicLong();
    private final List<Row> retryBatch = new ArrayList<>();
    private volatile JsonNode context;
    private boolean initialized;
    private long previousRead;
    private long outageWarning;
    private long reportedDropped;

    private record Row(String kind, String id, String revision, Long publishedMs, long receivedMs, String payload) {}

    QqqNewsShadowStore(JdbcTemplate jdbc, ObjectMapper mapper,
                       @Value("${coinscope.news.shadow.enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.enabled = enabled;
    }

    @PostConstruct void start() {
        if (enabled) worker.scheduleWithFixedDelay(this::cycle, 0, 1, TimeUnit.SECONDS);
    }

    @PreDestroy void close() { worker.shutdown(); }

    JsonNode context() { return context; }

    void acceptNews(JsonNode message, boolean backfill, Instant received) {
        if (!enabled || !message.isObject()) return;
        String id = message.path("id").asText();
        if (!id.matches("[0-9]{1,32}")) return;
        ObjectNode payload = mapper.createObjectNode().put("action", message.path("action").asInt(1))
                .put("type", message.path("type").asInt(-1));
        JsonNode upstream = message.path("data");
        boolean locked = upstream.path("lock").asBoolean();
        payload.put("locked", locked);
        copyText(payload, upstream, locked ? "vip_title" : "title", "title", 512);
        copyText(payload, upstream, locked ? "vip_desc" : "content", "content", 4096);
        if (!locked) {
            for (String field : PUBLIC_FIELDS) copyText(payload, upstream, field, field, 160);
        }
        offer(backfill ? "BACKFILL" : "LIVE", id, published(message.path("time").asText()), received, payload);
    }

    void disconnected(Instant received) {
        if (enabled) offer("GAP", received.toString(), null, received,
                mapper.createObjectNode().put("reason", "UPSTREAM_DISCONNECTED"));
    }

    public void observeDemoOpening(String instrument, String bar, String commandId, Instant time) {
        if (enabled && QuantInstruments.swap(instrument) && bar != null && OBSERVED_BARS.contains(bar)) {
            offer("OPEN", commandId, time.toEpochMilli(), time,
                    mapper.createObjectNode().put("instrument", instrument).put("bar", bar));
        }
    }

    private void offer(String kind, String id, Long published, Instant received, ObjectNode body) {
        String payload = body.toString();
        String revision = digest((published == null ? "" : published.toString()) + "\n" + payload);
        if (!inbox.offer(new Row(kind, id, revision, published, received.toEpochMilli(), payload))) dropped.incrementAndGet();
    }

    static Long published(String value) {
        try {
            if (value.endsWith("Z")) return Instant.parse(value).toEpochMilli();
            return LocalDateTime.parse(value, SOURCE_TIME).atZone(SHANGHAI).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static void copyText(ObjectNode to, JsonNode from, String key, String target, int limit) {
        JsonNode value = from.get(key);
        if (value == null || value.isNull() || !(value.isTextual() || value.isNumber())) return;
        String text = Jin10NewsFeed.plainText(value.asText()).strip();
        if (text.isEmpty()) return;
        int length = Math.min(limit, text.codePointCount(0, text.length()));
        to.put(target, text.substring(0, text.offsetByCodePoints(0, length)));
    }

    private static String digest(String input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private void cycle() {
        long now = System.currentTimeMillis();
        try {
            if (!initialized) {
                schema();
                initialized = true;
            }
            if (retryBatch.isEmpty()) inbox.drainTo(retryBatch, 64);
            if (!retryBatch.isEmpty()) {
                jdbc.batchUpdate(INSERT, retryBatch.stream().map(r ->
                        new Object[]{r.kind(), r.id(), r.revision(), r.publishedMs(), r.receivedMs(), r.payload()}).toList());
                retryBatch.clear();
            }
            long currentDropped = dropped.get();
            if (currentDropped > reportedDropped) {
                var gap = mapper.createObjectNode().put("reason", "ARCHIVE_QUEUE_OVERFLOW").put("count", currentDropped - reportedDropped);
                jdbc.update(INSERT, "GAP", "queue-" + now, digest(gap.toString()), null, now, gap.toString());
                reportedDropped = currentDropped;
            }
            if (now - previousRead >= 5_000) {
                context = jdbc.query("SELECT payload, updated_ms FROM qqq_news_shadow_state WHERE name='qqq'", rs -> {
                    if (!rs.next() || now - rs.getLong(2) > 45_000) return null;
                    try {
                        JsonNode data = mapper.readTree(rs.getString(1));
                        return data.isObject() ? data : null;
                    } catch (java.io.IOException ignored) {
                        return null;
                    }
                });
                previousRead = now;
            }
        } catch (RuntimeException exception) {
            if (now - outageWarning >= 60_000) {
                LOG.warn("Market news observation database temporarily unavailable ({})", exception.getClass().getSimpleName());
                outageWarning = now;
            }
            if (now - previousRead > 45_000) context = null;
        }
    }

    private void schema() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS qqq_news_inbox (
                    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                    kind VARCHAR(16) NOT NULL, external_id VARCHAR(64) NOT NULL, revision CHAR(64) NOT NULL,
                    published_ms BIGINT, received_ms BIGINT NOT NULL, payload JSON NOT NULL,
                    UNIQUE KEY qqq_news_revision (kind, external_id, revision),
                    KEY qqq_news_observation_time (kind, received_ms, id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS qqq_news_shadow_state (
                    name VARCHAR(32) PRIMARY KEY, payload JSON NOT NULL, updated_ms BIGINT NOT NULL
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS qqq_news_decision (
                    inbox_id BIGINT NOT NULL, phase VARCHAR(16) NOT NULL,
                    decided_ms BIGINT NOT NULL, payload JSON NOT NULL,
                    PRIMARY KEY (inbox_id, phase), KEY qqq_decision_time (decided_ms)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS qqq_news_source_value (
                    kind VARCHAR(16) NOT NULL, source_key VARCHAR(96) NOT NULL,
                    source_ms BIGINT NOT NULL, received_ms BIGINT NOT NULL, payload JSON NOT NULL,
                    PRIMARY KEY (kind, source_key, source_ms),
                    KEY qqq_news_source_seen (kind, source_key, received_ms)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
    }
}
