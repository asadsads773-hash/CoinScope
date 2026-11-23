package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.stockvision.storage.MarketHistoryLifecycle;
import com.stockvision.storage.MarketHistoryLifecycle.Phase;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class WatchlistHistorySyncServiceTest {
    private static final long NOW = Instant.parse("2026-10-14T12:00:00Z").toEpochMilli();
    private static final String INST = "QQQ-USDT-SWAP";
    private final ObjectMapper mapper = new ObjectMapper();
    private WatchlistHistoryJobStore store;
    private OkxPublicClient client;
    private CryptoCandleHistoryWriter writer;
    private MarketHistoryLifecycle lifecycle;
    private WatchlistHistorySyncService service;
    @BeforeEach void setup() {
        store = mock(WatchlistHistoryJobStore.class); client = mock(OkxPublicClient.class); writer = mock(CryptoCandleHistoryWriter.class);
        lifecycle = mock(MarketHistoryLifecycle.class);
        when(lifecycle.phase(INST)).thenReturn(Phase.ACTIVE);
        when(lifecycle.withLock(eq(INST), any())).thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(1)).get());
        service = new WatchlistHistorySyncService(store, client, writer, lifecycle, Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
    }
    @AfterEach void close() { service.close(); }
    private WatchlistHistoryJobStore.Job job(Long cursor, boolean complete, Long follow, long target, long head, long latest, long next, long pages) {
        var job = new WatchlistHistoryJobStore.Job(INST, "1m", cursor, complete, follow, target, head, latest,
                cursor, next, 0, 0, pages, pages * 100, null);
        when(store.activeJob(INST, "1m")).thenReturn(job);
        return job;
    }
    private ArrayNode row(long time, String close, String confirmed) {
        return mapper.createArrayNode().add(Long.toString(time)).add(close).add(close).add(close).add(close).add("1").add("1").add("1").add(confirmed);
    }
    private ArrayNode page(int count, long first) {
        ArrayNode rows = mapper.createArrayNode(); for (int i = 0; i < count; i++) rows.add(row(first - i * 60000L, "100", "1")); return rows;
    }
    @Test void firstPageSeedsAllHistoryCursorAndOnlyArchivesAlreadyClosedCandles() {
        when(client.get(anyString(), anyMap())).thenReturn(page(100, NOW));
        var job = job(null, false, null, 0, 0, 0, 0, 0); service.sync(job);
        @SuppressWarnings("unchecked") ArgumentCaptor<List<Candle>> captured = ArgumentCaptor.forClass(List.class);
        verify(writer).upsert(eq(INST), eq("1m"), captured.capture());
        assertEquals(99, captured.getValue().size());
        assertTrue(captured.getValue().stream().allMatch(candle -> candle.confirmed() && Instant.parse(candle.datetime()).toEpochMilli() + 60000 <= NOW));
        verify(store).saved(eq(job), eq(NOW - 99 * 60000L), eq(false), isNull(), eq(0L), eq(0L), eq(NOW - 60000),
                eq(NOW - 99 * 60000L), eq(NOW + 75000), eq(99));
    }
    @Test void backfillContinuesFromExactPersistedCursorAndStopsOnlyAtActualHistoryEnd() {
        when(client.get(anyString(), anyMap())).thenReturn(page(2, NOW - 101 * 60000L));
        var job = job(NOW - 100 * 60000L, false, null, 0, 0, NOW - 60000, NOW + 75000, 4); service.sync(job);
        verify(client).get(eq("/api/v5/market/history-candles"), argThat(query -> query.get("after").equals(Long.toString(NOW - 100 * 60000L))));
        verify(store).saved(eq(job), eq(NOW - 102 * 60000L), eq(true), isNull(), eq(0L), eq(0L), eq(NOW - 60000),
                eq(NOW - 102 * 60000L), eq(NOW + 75000), eq(2));
    }
    @Test void archiveFailureCannotAdvanceCursorOrImportCounters() {
        when(client.get(anyString(), anyMap())).thenReturn(page(2, NOW - 60000));
        doThrow(new IllegalStateException("storage offline")).when(writer).upsert(anyString(), anyString(), anyList());
        assertThrows(IllegalStateException.class, () -> service.sync(job(null, false, null, 0, 0, 0, 0, 0)));
        verify(store, never()).saved(any(), any(), anyBoolean(), any(), anyLong(), anyLong(), anyLong(), any(), anyLong(), anyInt());
    }
    @Test void longOutageBeginsPersistentCatchUpWithoutAdvancingPastUnfetchedGap() {
        when(client.get(anyString(), anyMap())).thenReturn(page(100, NOW));
        long target = NOW - 180 * 60000L;
        var job = job(NOW - 1000 * 60000L, false, null, 0, 0, target, 0, 50); service.sync(job);
        verify(store).saved(eq(job), eq(job.backfillCursor()), eq(false), eq(NOW - 99 * 60000L), eq(target),
                eq(NOW - 60000), eq(target), eq(NOW - 1000 * 60000L), eq(0L), eq(99));
    }
    @Test void restartCatchUpResumesAndPublishesNewHeadOnlyAfterReachingOldCheckpoint() {
        when(client.get(anyString(), anyMap())).thenReturn(page(100, NOW - 100 * 60000L));
        long target = NOW - 180 * 60000L;
        var job = job(NOW - 1000 * 60000L, false, NOW - 99 * 60000L, target, NOW - 60000, target, 0, 51); service.sync(job);
        verify(store).saved(eq(job), eq(job.backfillCursor()), eq(false), isNull(), eq(0L), eq(0L), eq(NOW - 60000),
                eq(NOW - 1000 * 60000L), eq(NOW + 75000), eq(80));
    }
    @Test void malformedNonemptyResponseNeverLooksLikeCompleteHistory() {
        when(client.get(anyString(), anyMap())).thenReturn(mapper.createArrayNode().add(mapper.createArrayNode().add("invalid")));
        assertThrows(RuntimeException.class, () -> service.sync(job(null, false, null, 0, 0, 0, 0, 0)));
        verifyNoInteractions(writer); verify(store, never()).saved(any(), any(), anyBoolean(), any(), anyLong(), anyLong(), anyLong(), any(), anyLong(), anyInt());
    }
    @Test void providerCursorLoopsAndConflictingRowsCannotChangeSavedHistory() {
        long cursor = NOW - 60000;
        when(client.get(anyString(), anyMap())).thenReturn(page(1, cursor));
        assertThrows(IllegalArgumentException.class, () -> service.sync(job(cursor, false, null, 0, 0, NOW, NOW + 60000, 1)));
        when(client.get(anyString(), anyMap())).thenReturn(mapper.createArrayNode().add(row(cursor, "100", "1")).add(row(cursor, "101", "1")));
        assertThrows(IllegalArgumentException.class, () -> service.sync(job(null, false, null, 0, 0, 0, 0, 0)));
        verifyNoInteractions(writer);
    }
    @Test void shanghaiDailyBoundariesAreAcceptedButUtcDailyRowsAreRejected() {
        var daily = new WatchlistHistoryJobStore.Job(INST, "1D", null, false, null, 0, 0, 0, null, 0, 0, 0, 0, 0, null);
        when(store.activeJob(INST, "1D")).thenReturn(daily);
        long open = Instant.parse("2026-10-12T16:00:00Z").toEpochMilli();
        when(client.get(anyString(), anyMap())).thenReturn(mapper.createArrayNode().add(row(open, "100", "1")));
        service.sync(daily); verify(writer).upsert(eq(INST), eq("1D"), anyList());
        when(client.get(anyString(), anyMap())).thenReturn(mapper.createArrayNode().add(row(open + 8 * 3600000L, "100", "1")));
        assertThrows(IllegalArgumentException.class, () -> service.sync(daily));
    }
    @Test void removedSnapshotCandidateCannotFetchIfNoActiveJobRemains() {
        var candidate = job(null, false, null, 0, 0, 0, 0, 0);
        when(store.activeJob(INST, "1m")).thenReturn(null);
        service.sync(candidate);
        verifyNoInteractions(client, writer);
    }
    @Test void responseFromOldGenerationCannotWriteIntoIdenticalReaddedJob() {
        var candidate = job(null, false, null, 0, 0, 0, 0, 0);
        when(lifecycle.generation(INST)).thenReturn(7L, 8L);
        when(client.get(anyString(), anyMap())).thenReturn(page(2, NOW - 60000));
        service.sync(candidate);
        verifyNoInteractions(writer);
        verify(store, never()).saved(any(), any(), anyBoolean(), any(), anyLong(), anyLong(), anyLong(), any(), anyLong(), anyInt());
    }
    @Test void failedResponseFromOldGenerationCannotMarkReaddedJobFailed() {
        var candidate = job(null, false, null, 0, 0, 0, 0, 0);
        when(lifecycle.generation(INST)).thenReturn(7L, 8L);
        when(client.get(anyString(), anyMap())).thenThrow(new IllegalStateException("provider offline"));
        assertThrows(IllegalStateException.class, () -> service.sync(candidate));
        verifyNoInteractions(writer);
        verify(store, never()).failed(any());
    }
}
