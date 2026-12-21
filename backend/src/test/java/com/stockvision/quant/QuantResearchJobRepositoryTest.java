package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class QuantResearchJobRepositoryTest {
    private JdbcTemplate jdbc;
    private QuantResearchJobRepository repository;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:research-repo-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                "sa", ""));
        var schema = new QuantResearchJobSchema(jdbc);
        schema.initialize();
        schema.initialize();
        repository = new QuantResearchJobRepository(jdbc);
    }

    @Test
    void staleLeaseIsReclaimedAndOldWorkerCannotOverwriteResult() {
        repository.insert(job("job-1", "key-1", 1_000));
        var first = repository.claimNext("BACKTEST", "worker-old", 2_000, 5_000, 2);
        assertNotNull(first);
        assertEquals(1, first.attempt());
        assertEquals("worker-old", first.leaseOwner());
        assertNull(repository.claimNext("BACKTEST", "worker-other", 3_000, 5_000, 2));

        var reclaimed = repository.claimNext("BACKTEST", "worker-new", 8_000, 5_000, 2);
        assertNotNull(reclaimed);
        assertEquals(2, reclaimed.attempt());
        assertEquals("worker-new", reclaimed.leaseOwner());
        assertEquals(first.startedAtMs(), reclaimed.startedAtMs());

        assertFalse(repository.complete("job-1", "worker-old", "{\"trades\":[]}", 8_500));
        assertTrue(repository.complete("job-1", "worker-new", "{\"trades\":[]}", 9_000));
        var completed = repository.findById("job-1").orElseThrow();
        assertEquals("SUCCEEDED", completed.status());
        assertNull(completed.leaseOwner());
        assertEquals("{\"trades\":[]}", completed.resultJson());
        assertEquals(4, repository.events("job-1", 0).size());
    }

    @Test
    void queuedCancellationBecomesTerminalAndPreventsClaim() {
        repository.insert(job("job-2", "key-2", 1_000));
        var cancelled = repository.cancel("job-2", "owner-1", 2_000).orElseThrow();
        assertEquals("CANCELLED", cancelled.status());
        assertTrue(cancelled.cancelRequested());
        assertNull(repository.claimNext("BACKTEST", "worker", 3_000, 5_000, 2));
        assertEquals("cancelled", repository.events("job-2", 0).get(1).type());
    }

    @Test
    void schemaRetainsExistingJobRowsOnRepeatedInitialization() {
        repository.insert(job("job-3", "key-3", 1_000));
        new QuantResearchJobSchema(jdbc).initialize();
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM quant_research_job", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM quant_research_job_event", Integer.class));
    }

    @Test
    void ownedClaimRunsOnlyRequestedQueuedJobAndLeavesOlderQueueUntouched() {
        repository.insert(job("old-queued", "key-old", 1_000));
        repository.insert(job("new-queued", "key-new", 2_000));

        var claimed = repository.claimOwned("new-queued", "owner-1", "worker-new",
                3_000, 5_000).orElseThrow();

        assertEquals("RUNNING", claimed.status());
        assertEquals("worker-new", claimed.leaseOwner());
        var older = repository.findById("old-queued").orElseThrow();
        assertEquals("QUEUED", older.status());
        assertNull(older.error());
        assertEquals(1, repository.events("old-queued", 0).size());
        assertEquals("running", repository.events("new-queued", 0).get(1).type());
    }

    @Test
    void expiredRecoverableLeaseIsReclaimedWhileExhaustedBecomesFailed() {
        repository.insert(job("recover", "key-recover", 1_000));
        var first = repository.claimNext("BACKTEST", "worker-old", 2_000, 5_000, 2);
        assertNotNull(first);
        assertNull(repository.claimOwned("recover", "owner-1", "worker-too-early",
                3_000, 5_000).orElse(null));

        var resumed = repository.claimOwned("recover", "owner-1", "worker-new",
                8_000, 5_000).orElseThrow();
        assertEquals("worker-new", resumed.leaseOwner());
        assertEquals(2, resumed.attempt());
        assertTrue(repository.complete("recover", "worker-new", "{\"ok\":true}", 8_500));

        repository.insert(job("exhausted", "key-exhausted", 9_000));
        repository.claimNext("BACKTEST", "worker-a", 10_000, 5_000, 1);
        assertNull(repository.claimNext("BACKTEST", "worker-b", 16_000, 5_000, 1));
        assertEquals("FAILED", repository.findById("exhausted").orElseThrow().status());
    }

    @Test
    void terminalStateRemainsQueryableAfterRepositoryRecreation() {
        repository.insert(job("terminal", "key-terminal", 1_000));
        repository.claimOwned("terminal", "owner-1", "worker", 2_000, 5_000).orElseThrow();
        assertTrue(repository.complete("terminal", "worker", "{\"ok\":true}", 3_000));

        var restarted = new QuantResearchJobRepository(jdbc);

        var reopened = restarted.findById("terminal").orElseThrow();
        assertEquals("SUCCEEDED", reopened.status());
        assertEquals("{\"ok\":true}", reopened.resultJson());
        assertEquals(3, restarted.events("terminal", 0).size());
    }

    private QuantResearchJobRepository.NewJob job(String id, String key, long createdAt) {
        return new QuantResearchJobRepository.NewJob(
                id, "BACKTEST", "operator", "owner-1", key,
                "a".repeat(64), "b".repeat(64), "c".repeat(64),
                "double-ma", "1.0.0", "vnpy-cta@fixture:code@" + "d".repeat(64),
                new BigDecimal("200"), "{\"inputDigest\":\"c\"}", createdAt);
    }
}
