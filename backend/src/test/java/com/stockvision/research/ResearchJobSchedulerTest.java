package com.stockvision.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class ResearchJobSchedulerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void catchesUpEachMissedCloseOnceAcrossMultiplePeriods() {
        ResearchProperties properties = properties(3);
        List<Instant> btc = new ArrayList<>();
        ResearchJobService jobs = mock(ResearchJobService.class);
        when(jobs.triggerScheduledAt(anyString(), any(), any())).thenAnswer(invocation -> {
            String market = invocation.getArgument(0);
            Instant closedAt = invocation.getArgument(1);
            if (ResearchMarkets.BTC.equals(market)) btc.add(closedAt);
            return submitted(closedAt, "job-" + market + "-" + closedAt.toEpochMilli());
        });
        ResearchScheduleState state = new ResearchScheduleState();
        ResearchJobScheduler scheduler = new ResearchJobScheduler(properties, jobs, state);
        scheduler.runAt(Instant.parse("2026-12-18T00:05:00Z"));
        btc.clear();

        scheduler.runAt(Instant.parse("2026-12-18T12:05:00Z"));

        assertEquals(List.of(Instant.parse("2026-12-18T04:00:00Z"), Instant.parse("2026-12-18T08:00:00Z"),
                Instant.parse("2026-12-18T12:00:00Z")), btc);
        ObjectNode snapshot = state.snapshot(MAPPER, Map.of(), 3);
        assertEquals(0, snapshot.path("closingGapCount").asInt());
        assertEquals(0, snapshot.path("skippedCount").asInt());
        assertEquals("2026-12-18T12:00:00Z", snapshot.path("lastScannedCloseAt").asText());
    }

    @Test
    void lateDataStaysPendingAndRetriesTheOriginalCloseWithoutDuplicatingIt() {
        ResearchProperties properties = properties(3);
        ResearchJobService jobs = mock(ResearchJobService.class);
        AtomicInteger attempts = new AtomicInteger();
        when(jobs.triggerScheduledAt(anyString(), any(), any())).thenAnswer(invocation -> {
            Instant closedAt = invocation.getArgument(1);
            if (attempts.getAndIncrement() < 4) {
                return new ResearchJobService.ScheduledTrigger(invocation.getArgument(0), closedAt,
                        "PENDING", "DATA_NOT_READY", null);
            }
            return submitted(closedAt, "job-" + invocation.getArgument(0) + "-" + closedAt.toEpochMilli());
        });
        ResearchScheduleState state = new ResearchScheduleState();
        ResearchJobScheduler scheduler = new ResearchJobScheduler(properties, jobs, state);
        Instant now = Instant.parse("2026-12-18T08:05:00Z");

        scheduler.runAt(now);
        ObjectNode pending = state.snapshot(MAPPER, Map.of(), 3);
        assertEquals(4, pending.path("closingGapCount").asInt());
        assertEquals("DATA_NOT_READY", pending.path("markets").get(0).path("pendingBuckets").get(0)
                .path("reason").asText());

        scheduler.runAt(now);
        ObjectNode caughtUp = state.snapshot(MAPPER, Map.of(), 3);
        assertEquals(0, caughtUp.path("closingGapCount").asInt());
        verify(jobs, times(8)).triggerScheduledAt(anyString(), any(), any());
        for (var call : org.mockito.Mockito.mockingDetails(jobs).getInvocations()) {
            assertEquals(Instant.parse("2026-12-18T08:00:00Z"), call.getArgument(1));
        }
    }

    @Test
    void rapidAndConcurrentTriggersCannotWriteTheSameCloseTwice() throws Exception {
        ResearchProperties properties = properties(3);
        ResearchJobService jobs = submittedJobs();
        ResearchScheduleState state = new ResearchScheduleState();
        ResearchJobScheduler scheduler = new ResearchJobScheduler(properties, jobs, state);
        Instant now = Instant.parse("2026-12-18T08:05:00Z");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> first = pool.submit(() -> {
                start.await();
                scheduler.runAt(now);
                return null;
            });
            Future<?> second = pool.submit(() -> {
                start.await();
                scheduler.runAt(now);
                return null;
            });
            start.countDown();
            first.get();
            second.get();
        } finally {
            pool.shutdownNow();
        }
        scheduler.runAt(now);

        verify(jobs, times(4)).triggerScheduledAt(anyString(), any(), any());
    }

    @Test
    void catchUpLimitExplicitlySkipsOlderBucketsAndProcessesOnlyTheConfiguredBound() {
        ResearchProperties properties = properties(2);
        List<Instant> btc = new ArrayList<>();
        ResearchJobService jobs = mock(ResearchJobService.class);
        when(jobs.triggerScheduledAt(anyString(), any(), any())).thenAnswer(invocation -> {
            String market = invocation.getArgument(0);
            Instant closedAt = invocation.getArgument(1);
            if (ResearchMarkets.BTC.equals(market)) btc.add(closedAt);
            return submitted(closedAt, "job-" + market + "-" + closedAt.toEpochMilli());
        });
        ResearchScheduleState state = new ResearchScheduleState();
        ResearchJobScheduler scheduler = new ResearchJobScheduler(properties, jobs, state);
        scheduler.runAt(Instant.parse("2026-12-18T00:05:00Z"));
        btc.clear();

        scheduler.runAt(Instant.parse("2026-12-18T20:05:00Z"));

        assertEquals(List.of(Instant.parse("2026-12-18T16:00:00Z"), Instant.parse("2026-12-18T20:00:00Z")), btc);
        ObjectNode snapshot = state.snapshot(MAPPER, Map.of(), 2);
        assertEquals(12, snapshot.path("skippedCount").asInt());
        assertEquals("BACKFILL_LIMIT", snapshot.path("markets").get(0).path("lastSkipReason").asText());
    }

    @Test
    void disabledScheduleWritesAnExplicitSkipWithoutSubmittingJobs() {
        ResearchProperties properties = properties(3);
        properties.setScheduleEnabled(false);
        ResearchJobService jobs = mock(ResearchJobService.class);
        ResearchScheduleState state = new ResearchScheduleState();
        Instant now = Instant.parse("2026-12-18T08:05:00Z");
        ResearchJobScheduler scheduler = new ResearchJobScheduler(properties, jobs, state,
                Clock.fixed(now, ZoneOffset.UTC));

        scheduler.scheduledTick();

        verify(jobs, never()).triggerScheduledAt(anyString(), any(), any());
        ObjectNode snapshot = state.snapshot(MAPPER, Map.of(), 3);
        assertEquals(4, snapshot.path("skippedCount").asInt());
        assertEquals("SCHEDULE_DISABLED", snapshot.path("markets").get(0).path("lastSkipReason").asText());
    }

    @Test
    void closeGraceDiscoversTheBucketBeforeProcessingSoARestartCannotLoseIt() {
        ResearchProperties properties = properties(3);
        properties.setCloseGraceMs(90_000);
        ResearchJobService jobs = mock(ResearchJobService.class);
        ResearchScheduleState state = new ResearchScheduleState();
        Instant closedAt = Instant.parse("2026-12-18T08:00:00Z");
        ResearchJobScheduler scheduler = new ResearchJobScheduler(properties, jobs, state);

        scheduler.runAt(closedAt.plusSeconds(10));
        verify(jobs, never()).triggerScheduledAt(anyString(), any(), any());
        assertEquals(4, state.snapshot(MAPPER, Map.of(), 3).path("closingGapCount").asInt());

        when(jobs.triggerScheduledAt(anyString(), any(), any())).thenAnswer(invocation ->
                submitted(invocation.getArgument(1), "job-" + invocation.getArgument(0)));
        scheduler.runAt(closedAt.plusSeconds(91));

        verify(jobs, times(4)).triggerScheduledAt(anyString(), eq(closedAt), any());
        assertEquals(0, state.snapshot(MAPPER, Map.of(), 3).path("closingGapCount").asInt());
    }

    @Test
    void durableLedgerKeepsPendingReasonAcrossAProcessRestart() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:schedule-ledger-" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        Instant now = Instant.parse("2026-12-18T08:05:00Z");
        Instant closedAt = Instant.parse("2026-12-18T08:00:00Z");
        ResearchScheduleState first = new ResearchScheduleState(jdbc);
        first.beginWindow(ResearchMarkets.BTC, closedAt, 6, 6, now);
        first.attempt(ResearchMarkets.BTC, closedAt, now);
        first.pending(ResearchMarkets.BTC, closedAt, ResearchScheduleState.PENDING, "DATA_NOT_READY", now);

        ResearchScheduleState restarted = new ResearchScheduleState(jdbc);
        List<ResearchScheduleState.Bucket> due = restarted.beginWindow(ResearchMarkets.BTC, closedAt, 6, 6,
                now.plusSeconds(900));
        ObjectNode snapshot = restarted.snapshot(MAPPER, Map.of(ResearchMarkets.BTC, true), 6);

        assertEquals(1, due.size());
        assertEquals("PENDING", due.getFirst().status());
        assertEquals("DATA_NOT_READY", due.getFirst().reason());
        assertEquals(1, snapshot.path("closingGapCount").asInt());
        assertNotNull(snapshot.path("markets").get(0).path("pendingBuckets").get(0));
        assertTrue(snapshot.path("markets").get(0).path("lastError").asText().contains("DATA_NOT_READY"));
        assertFalse(snapshot.path("markets").get(0).path("lastAttemptAt").isNull());
    }

    @Test
    void closingTheScheduleDoesNotEraseAnUnknownSubmissionBucket() {
        ResearchScheduleState state = new ResearchScheduleState();
        Instant closedAt = Instant.parse("2026-12-18T08:00:00Z");
        Instant now = Instant.parse("2026-12-18T08:05:00Z");
        state.beginWindow(ResearchMarkets.BTC, closedAt, 3, 3, now);
        state.attempt(ResearchMarkets.BTC, closedAt, now);
        state.pending(ResearchMarkets.BTC, closedAt, ResearchScheduleState.PENDING_UNKNOWN,
                "SUBMISSION_UNKNOWN:test-key", now);

        state.markClosed(closedAt, 3, "SCHEDULE_DISABLED", now.plusSeconds(60));

        List<ResearchScheduleState.Bucket> rows = state.rows(ResearchMarkets.BTC);
        assertEquals("PENDING_UNKNOWN", rows.getFirst().status());
        assertEquals("SUBMISSION_UNKNOWN:test-key", rows.getFirst().reason());
        assertEquals(1, rows.getFirst().attempts());
    }

    private ResearchProperties properties(int maxCatchUp) {
        ResearchProperties properties = new ResearchProperties();
        properties.setApiUrl("http://127.0.0.1:18130");
        properties.setJobsEnabled(true);
        properties.setScheduleEnabled(true);
        properties.setCloseGraceMs(0);
        properties.setScheduleMaxCatchUpBuckets(maxCatchUp);
        properties.setScheduleMaxAttempts(3);
        return properties;
    }

    private ResearchJobService submittedJobs() {
        ResearchJobService jobs = mock(ResearchJobService.class);
        when(jobs.triggerScheduledAt(anyString(), any(), any())).thenAnswer(invocation -> {
            Instant closedAt = invocation.getArgument(1);
            return submitted(closedAt, "job-" + invocation.getArgument(0) + "-" + closedAt.toEpochMilli());
        });
        return jobs;
    }

    private ResearchJobService.ScheduledTrigger submitted(Instant closedAt, String jobId) {
        ObjectNode job = MAPPER.createObjectNode().put("jobId", jobId).put("status", "QUEUED");
        return new ResearchJobService.ScheduledTrigger(ResearchMarkets.BTC, closedAt, "SUBMITTED", null, job);
    }
}
