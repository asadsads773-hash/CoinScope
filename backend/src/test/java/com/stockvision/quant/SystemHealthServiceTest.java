package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockvision.jin10.Jin10QuoteGateway;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.client.RestClient;

class SystemHealthServiceTest {
    private final Instant start = Instant.parse("2026-12-18T04:00:00Z");
    private final MutableClock clock = new MutableClock(start);
    private final ObjectMapper mapper = new ObjectMapper();
    private final Jin10QuoteGateway jin10 = mock(Jin10QuoteGateway.class);
    private final QuantHealthClient runner = mock(QuantHealthClient.class);
    private final TaskHeartbeatRegistry heartbeats = new TaskHeartbeatRegistry(clock);
    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:systemHealth;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
    private final SystemHealthService service = new SystemHealthService(jdbc, jin10, runner, heartbeats,
            mapper, new ApplicationBuildInfo("1.2.3", "abc1234", "2026-12-18T03:00:00Z"), clock,
            Duration.ofSeconds(45), Duration.ofSeconds(20), Duration.ofSeconds(120));

    @BeforeEach
    void prepare() {
        jdbc.execute("DROP TABLE IF EXISTS crypto_ticker_latest");
        jdbc.execute("CREATE TABLE crypto_ticker_latest(ticker_time TIMESTAMP)");
        when(runner.health()).thenReturn(mapper.createObjectNode().put("status", "UP"));
        markMarket(start);
    }

    @Test
    void sampleExposesDatabaseMarketRunnerAndTaskHealth() {
        heartbeat(start);
        var result = service.sample();
        assertEquals("HEALTHY", result.path("status").asText());
        assertEquals("1.2.3", result.path("version").asText());
        assertEquals("1.2.3", result.path("build").path("version").asText());
        assertEquals("UP", result.path("components").path("database").path("status").asText());
        assertEquals("UP", result.path("components").path("market").path("okx").path("status").asText());
        assertEquals("UP", result.path("components").path("market").path("jin10").path("status").asText());
        assertEquals("UP", result.path("components").path("runner").path("status").asText());
        assertEquals(2, result.path("components").path("tasks").path("items").size());
        assertEquals(start.toEpochMilli(), result.path("sampledAt").asLong());
    }

    @Test
    void failedStaleAndRecoveredTaskHeartbeatsAreDistinct() {
        heartbeat(start);
        heartbeats.failure(TaskHeartbeatRegistry.DEMO_STRATEGY);
        var failed = service.sample();
        assertEquals("DEGRADED", failed.path("status").asText());
        assertEquals("DOWN", taskStatus(failed, TaskHeartbeatRegistry.DEMO_STRATEGY));
        assertEquals(start.toEpochMilli(),
                task(failed, TaskHeartbeatRegistry.DEMO_STRATEGY).path("lastSuccessAt").asLong());

        Instant later = start.plusSeconds(21);
        clock.set(later);
        markMarket(later);
        var stale = service.sample();
        assertEquals("STALE", taskStatus(stale, TaskHeartbeatRegistry.DEMO_STRATEGY));
        assertEquals("STALE", taskStatus(stale, TaskHeartbeatRegistry.REAL_STRATEGY));

        heartbeat(later);
        var recovered = service.sample();
        assertEquals("HEALTHY", recovered.path("status").asText());
        assertEquals("UP", taskStatus(recovered, TaskHeartbeatRegistry.DEMO_STRATEGY));
        assertEquals("UP", taskStatus(recovered, TaskHeartbeatRegistry.REAL_STRATEGY));
    }

    @Test
    void aStoppedSamplerBecomesStaleAndNeverShowsOldDataAsHealthy() {
        heartbeat(start);
        service.sample();
        clock.set(start.plusSeconds(46));
        var stale = service.snapshot();
        assertEquals("STALE", stale.path("status").asText());
        assertEquals("健康采样已过期，等待后台采样恢复。", stale.path("message").asText());
    }

    @Test
    void unknownBeforeFirstSampleAndUnavailableDatabaseAreReported() {
        var unknown = service.snapshot();
        assertEquals("UNKNOWN", unknown.path("status").asText());
        assertEquals("UNKNOWN", unknown.path("components").path("database").path("status").asText());

        JdbcTemplate broken = mock(JdbcTemplate.class);
        when(broken.queryForObject("SELECT 1", Integer.class)).thenThrow(new IllegalStateException("offline"));
        var down = new SystemHealthService(broken, jin10, runner, heartbeats, mapper,
                new ApplicationBuildInfo("1.2.3", "abc1234", "known"), clock,
                Duration.ofSeconds(45), Duration.ofSeconds(20), Duration.ofSeconds(120)).sample();
        assertEquals("DOWN", down.path("status").asText());
        assertEquals("DOWN", down.path("components").path("database").path("status").asText());
    }

    @Test
    void springWiresBuildInfoProbeClientSchedulerAndHeartbeatRegistry() {
        new ApplicationContextRunner()
                .withUserConfiguration(SystemHealthService.class, SystemHealthScheduling.class,
                        TaskHeartbeatRegistry.class, ApplicationBuildInfo.class, QuantHealthClient.class)
                .withPropertyValues("coinscope.build.version=9.9.9", "coinscope.build.revision=phase1",
                        "coinscope.build.time=2026-12-18T04:00:00Z",
                        "coinscope.health.initial-delay-ms=600000")
                .withBean("quantHealthRestClient", RestClient.class, () -> RestClient.builder().build())
                .withBean(JdbcTemplate.class, () -> jdbc)
                .withBean(Jin10QuoteGateway.class, () -> jin10)
                .withBean(ObjectMapper.class, () -> mapper)
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals("9.9.9", context.getBean(ApplicationBuildInfo.class).version());
                    assertNotNull(context.getBean("systemHealthScheduler"));
                    assertNotNull(context.getBean(TaskHeartbeatRegistry.class));
                    assertNotNull(context.getBean(QuantHealthClient.class));
                    assertNotNull(context.getBean(SystemHealthService.class));
                });
    }

    private void heartbeat(Instant at) {
        clock.set(at);
        heartbeats.success(TaskHeartbeatRegistry.DEMO_STRATEGY);
        heartbeats.success(TaskHeartbeatRegistry.REAL_STRATEGY);
    }

    private void markMarket(Instant at) {
        jdbc.update("DELETE FROM crypto_ticker_latest");
        jdbc.update("INSERT INTO crypto_ticker_latest VALUES(?)", Timestamp.from(at.minusSeconds(5)));
        when(jin10.status()).thenReturn(new Jin10QuoteGateway.Status(true, Jin10QuoteGateway.State.CONNECTED,
                true, "config", "fixture", null, at.minusSeconds(4).toString(), 12));
        when(jin10.isFresh()).thenReturn(true);
    }

    private String taskStatus(com.fasterxml.jackson.databind.JsonNode result, String id) {
        return task(result, id).path("status").asText();
    }

    private com.fasterxml.jackson.databind.JsonNode task(com.fasterxml.jackson.databind.JsonNode result, String id) {
        for (var item : result.path("components").path("tasks").path("items")) {
            if (id.equals(item.path("id").asText())) return item;
        }
        fail("Missing task heartbeat " + id);
        return mapper.nullNode();
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        void set(Instant value) {
            instant = value;
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return instant; }
    }
}
