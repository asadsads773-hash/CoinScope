package com.stockvision.storage;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CandleArchiveWorkerTest {
    private static final long OLD_TIME = Instant.parse("2020-01-01T00:00:00Z").toEpochMilli();
    private JdbcTemplate jdbc;
    private TransactionTemplate transaction;
    private ClickHouseCandleClient cold;
    private CandleArchiveWorker worker;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        transaction = mock(TransactionTemplate.class);
        cold = mock(ClickHouseCandleClient.class);
        worker = new CandleArchiveWorker(jdbc, transaction, cold, mock(MarketStorageSchema.class), 1000, 2);
    }

    @Test
    void failedInsertRetainsMySqlPayloadAndSchedulesRetry() {
        List<StoredCandle> pending = queue(row(OLD_TIME, 17));
        doThrow(new IllegalStateException("Unavailable")).when(cold).insert(pending);

        worker.archive();

        verify(cold, never()).verify(anyList());
        assertRetainedAndRetrying();
    }

    @Test
    void failedReadBackRetainsMySqlPayloadEvenAfterInsertSucceeds() {
        List<StoredCandle> pending = queue(row(OLD_TIME, 17));
        when(cold.verify(pending)).thenThrow(new IllegalStateException("Read-back unavailable"));

        worker.archive();

        verify(cold).insert(pending);
        assertRetainedAndRetrying();
    }

    @ParameterizedTest
    @EnumSource(InvalidVerification.class)
    void unverifiedPayloadNeverTriggersCleanup(InvalidVerification invalid) {
        StoredCandle pendingRow = row(OLD_TIME, 17);
        List<StoredCandle> pending = queue(pendingRow);
        StoredCandle readBack = switch (invalid) {
            case MISSING -> null;
            case OLDER_REVISION -> row(OLD_TIME, 16);
            case DIFFERENT_PRICE -> new StoredCandle(1, 1, 0, OLD_TIME, BigDecimal.ONE, BigDecimal.TEN,
                    BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ONE, BigDecimal.TEN, 2, 1, OLD_TIME, 17);
            case DIFFERENT_SOURCE -> new StoredCandle(1, 1, 0, OLD_TIME, BigDecimal.TEN, BigDecimal.TEN,
                    BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ONE, BigDecimal.TEN, 2, 2, OLD_TIME, 17);
            case DIFFERENT_OBSERVATION -> new StoredCandle(1, 1, 0, OLD_TIME, BigDecimal.TEN, BigDecimal.TEN,
                    BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ONE, BigDecimal.TEN, 2, 1, OLD_TIME + 1, 17);
        };
        when(cold.verify(pending)).thenReturn(readBack == null ? Map.of() : Map.of(readBack.key(), readBack));

        worker.archive();

        assertRetainedAndRetrying();
    }

    @Test
    void validatesTheWholeBatchBeforeDeletingAnyVerifiedRows() {
        StoredCandle first = row(OLD_TIME, 17);
        StoredCandle missing = row(OLD_TIME + 60_000, 18);
        List<StoredCandle> pending = queue(first, missing);
        when(cold.verify(pending)).thenReturn(Map.of(first.key(), first));

        worker.archive();

        assertRetainedAndRetrying();
    }

    @Test
    void cleanupTargetsExpiredPendingRevisionsAndProtectsProvisionalRows() {
        StoredCandle expired = row(OLD_TIME, 17);
        StoredCandle recent = row(Instant.now().toEpochMilli(), 18);
        List<StoredCandle> pending = queue(expired, recent);
        // Another writer may have already archived revision 19. Cleanup must still target
        // revision 17, so a concurrently updated MySQL row cannot match the delete predicate.
        StoredCandle newerColdRevision = row(OLD_TIME, 19);
        when(cold.verify(pending)).thenReturn(Map.of(expired.key(), newerColdRevision, recent.key(), recent));
        doAnswer(invocation -> {
            Consumer<TransactionStatus> callback = invocation.getArgument(0);
            callback.accept(mock(TransactionStatus.class));
            return null;
        }).when(transaction).executeWithoutResult(any());

        worker.archive();

        var order = inOrder(cold, transaction, jdbc);
        order.verify(jdbc).query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<StoredCandle>>any());
        order.verify(cold).insert(pending);
        order.verify(cold).verify(pending);
        order.verify(transaction).executeWithoutResult(any());
        ArgumentCaptor<String> deletes = ArgumentCaptor.forClass(String.class);
        order.verify(jdbc, times(2)).update(deletes.capture());
        String hotDelete = deletes.getAllValues().get(0);
        String outboxDelete = deletes.getAllValues().get(1);
        String revisionPredicate = "(instrument_id,interval_id,price_basis,open_time,version) IN";
        assertThat(hotDelete).startsWith("DELETE FROM market_candle_hot ")
                .contains("state<>1", revisionPredicate, "(1,1,0," + OLD_TIME + ",17)")
                .doesNotContain("(1,1,0," + recent.openTime() + ",18)", "(1,1,0," + OLD_TIME + ",19)");
        assertThat(outboxDelete).startsWith("DELETE FROM market_candle_outbox ")
                .contains(revisionPredicate, "(1,1,0," + OLD_TIME + ",17)", "(1,1,0," + recent.openTime() + ",18)")
                .doesNotContain("(1,1,0," + OLD_TIME + ",19)");
        Map<String, Object> status = worker.status(false);
        assertThat(status).containsEntry("deliveredThisRun", 2L).containsEntry("warning", null);
        assertThat(status.get("lastSuccess")).isNotNull();
    }

    private List<StoredCandle> queue(StoredCandle... rows) {
        List<StoredCandle> pending = List.of(rows);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<StoredCandle>>any())).thenReturn(pending);
        return pending;
    }

    private void assertRetainedAndRetrying() {
        verify(jdbc, never()).update(anyString());
        verifyNoInteractions(transaction);
        Map<String, Object> status = worker.status(false);
        assertThat(status).containsEntry("deliveredThisRun", 0L).containsEntry("lastSuccess", null);
        assertThat(status.get("warning")).isNotNull();
        assertThat(status.get("retryAt")).isNotNull();
    }

    private static StoredCandle row(long time, long version) {
        return new StoredCandle(1, 1, 0, time, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN,
                BigDecimal.ONE, BigDecimal.TEN, 2, 1, time, version);
    }

    private enum InvalidVerification {
        MISSING, OLDER_REVISION, DIFFERENT_PRICE, DIFFERENT_SOURCE, DIFFERENT_OBSERVATION
    }
}
