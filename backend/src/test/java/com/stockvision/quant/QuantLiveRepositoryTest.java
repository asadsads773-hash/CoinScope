package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class QuantLiveRepositoryTest {
    private final ObjectMapper json = new ObjectMapper();
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final QuantLiveRepository repository = new QuantLiveRepository(jdbc, json, mock(QuantLiveSchema.class));

    @Test void accountSessionQueryDoesNotSilentlyTruncateAtThirtyAndInstrumentLedgerIncludesStoppedSessions() {
        List<QuantLiveModels.Session> rows = new ArrayList<>();
        for (int index = 0; index < 51; index++) rows.add(session(index == 0 ? "STOPPED" : "RUNNING"));
        doReturn(rows).when(jdbc).query(anyString(), any(RowMapper.class), any(Object[].class));
        assertEquals(51, repository.sessions(rows.getFirst().accountId()).size());
        assertEquals(51, repository.instrumentSessions("BTC-USDT-SWAP").size());
        var sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc, times(2)).query(sql.capture(), any(RowMapper.class), any(Object[].class));
        assertTrue(sql.getAllValues().stream().noneMatch(value -> value.toUpperCase().contains("LIMIT")));
        assertFalse(sql.getAllValues().getLast().contains("active_key"), "Stopped fills must remain in the global ledger");
    }

    @Test void activeMarkerUsesUniqueThirtyTwoCharacterSessionIdWithinExistingSchema() {
        var session = session("STARTING"); repository.insert(session);
        var args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(contains("INSERT INTO quant_live_session"), args.capture());
        assertEquals(session.sessionId().replace("-", ""), args.getValue()[11]);
        assertEquals(32, args.getValue()[11].toString().length());
        assertNotEquals(session.instId(), args.getValue()[11]);
    }

    private QuantLiveModels.Session session(String status) {
        Instant now = Instant.parse("2026-10-18T00:00:00Z");
        return new QuantLiveModels.Session(UUID.randomUUID().toString(), UUID.randomUUID().toString(), "double-ma", "双均线",
                "BTC-USDT-SWAP", "15m", json.createObjectNode(), BigDecimal.ONE, new BigDecimal("0.1"), status, "STOPPED",
                now, now, null, null, "", json.createObjectNode());
    }
}
