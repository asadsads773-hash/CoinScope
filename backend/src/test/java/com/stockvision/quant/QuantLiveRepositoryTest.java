package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.server.ResponseStatusException;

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

    @Test void summaryOnlyReturnsTheOwnersRowsFromTheSelectedEnvironment() {
        var db = new JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:quantSummary;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        for (var env : OkxTradingEnvironment.values()) {
            db.execute(env.tableSql("""
                CREATE TABLE quant_live_session(session_id VARCHAR(36), account_id VARCHAR(36), strategy_name VARCHAR(50),
                inst_id VARCHAR(32), bar VARCHAR(8), status VARCHAR(20), updated_at TIMESTAMP, created_at TIMESTAMP)
                """));
            for (String account : List.of("alice", "bob")) {
                db.update(env.tableSql("INSERT INTO quant_live_session VALUES(?,?,?,?,?,?,?,?)"),
                        account, account, env.name(), "BTC-USDT-SWAP", "4H", "RUNNING", Timestamp.from(Instant.EPOCH), Timestamp.from(Instant.EPOCH));
            }
            var rows = new QuantLiveRepository(db,json,mock(QuantLiveSchema.class),env).summaries("alice");
            assertEquals(List.of(new QuantLiveModels.SessionSummary("alice",env.name(),"BTC-USDT-SWAP","4H","RUNNING",Instant.EPOCH)), rows);
        }
    }

    @Test void demoActiveMarkerAllowsDifferentTemplatesAndPeriodsInTheSameInstrument() {
        var session = session("STARTING"); repository.insert(session);
        var args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(contains("INSERT INTO quant_live_session"), args.capture());
        assertEquals(session.instId() + "|" + session.bar() + "|" + session.templateId(), args.getValue()[11]);
    }

    @Test void productionExecutionOwnsSeparateTablesAndLocksOneInstancePerInstrument() {
        var real = new QuantLiveRepository(jdbc, json, mock(QuantLiveSchema.class), OkxTradingEnvironment.REAL);
        var row = session("STARTING");
        real.insert(row);
        real.active();
        real.recover(Instant.now());
        var args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(contains("INSERT INTO quant_real_session"), args.capture());
        assertEquals(row.instId(), args.getValue()[11]);
        verify(jdbc).query(contains("FROM quant_real_session WHERE active_key"), any(RowMapper.class));
        verify(jdbc, times(2)).update(contains("UPDATE quant_real_session"), any(Timestamp.class));
    }

    @Test void springWiresTheDefaultDemoAndNamedRealExecutorToTheirOwnRepositories() {
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withUserConfiguration(QuantRealExecutionConfiguration.class, QuantLiveService.class,
                        QuantLiveRepository.class, OKXDemoGateway.class, QuantLiveWorker.class)
                .withBean(JdbcTemplate.class, () -> jdbc)
                .withBean(ObjectMapper.class, () -> json)
                .withBean(QuantLiveSchema.class, () -> mock(QuantLiveSchema.class))
                .withBean(QuantTradingService.class, () -> mock(QuantTradingService.class))
                .withBean(QuantServiceClient.class, () -> mock(QuantServiceClient.class))
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertSame(context.getBean("quantLiveService"), context.getBean(QuantLiveService.class));
                    assertNotSame(context.getBean("quantRealLiveService"), context.getBean(QuantLiveService.class));
                    verify(jdbc, times(2)).update(contains("UPDATE quant_live_session"), any(Timestamp.class));
                    verify(jdbc, times(2)).update(contains("UPDATE quant_real_session"), any(Timestamp.class));
                });
    }
    @Test void restartPreservesManualStopAndTerminalRowsWhileMarkingRunningForReconciliation() {
        var dataSource=new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:h2:mem:recovery;MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var db=new JdbcTemplate(dataSource);
        db.execute("DROP TABLE IF EXISTS quant_live_session");
        db.execute("CREATE TABLE quant_live_session(session_id INT PRIMARY KEY,status VARCHAR(20),terminal_status VARCHAR(20),updated_at TIMESTAMP,message VARCHAR(1200),active_key VARCHAR(40))");
        db.update("INSERT INTO quant_live_session VALUES(1,'RUNNING','STOPPED',NULL,'','1'),(2,'STOPPING','STOPPED',NULL,'manual stop','2'),(3,'STARTING','STOPPED',NULL,'','3'),(4,'STOPPED','STOPPED',NULL,'',NULL)");
        new QuantLiveRepository(db,json,mock(QuantLiveSchema.class)).recover(Instant.now());
        assertEquals("RECOVERING",db.queryForObject("SELECT status FROM quant_live_session WHERE session_id=1",String.class));
        assertEquals("STOPPED",db.queryForObject("SELECT terminal_status FROM quant_live_session WHERE session_id=2",String.class));
        assertEquals("manual stop",db.queryForObject("SELECT message FROM quant_live_session WHERE session_id=2",String.class));
        assertEquals("STOPPING",db.queryForObject("SELECT status FROM quant_live_session WHERE session_id=3",String.class));
        assertEquals("STOPPED",db.queryForObject("SELECT status FROM quant_live_session WHERE session_id=4",String.class));
        new QuantLiveRepository(db,json,mock(QuantLiveSchema.class)).recover(Instant.now());
        assertEquals("RECOVERING",db.queryForObject("SELECT status FROM quant_live_session WHERE session_id=1",String.class));
    }

    @Test void flatConfirmationMarksOnlySelectedOwnedTerminalRowsAndRechecksActiveMarker() {
        var dataSource = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:flat_reconciliation;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var db = new JdbcTemplate(dataSource);
        db.execute("""
            CREATE TABLE quant_live_session(session_id VARCHAR(40) PRIMARY KEY, account_id VARCHAR(40),
              inst_id VARCHAR(40), status VARCHAR(20), active_key VARCHAR(40), flat_reconciled_at TIMESTAMP)
            """);
        db.update("""
            INSERT INTO quant_live_session VALUES
              ('selected','owner','BTC-USDT-SWAP','STOPPED',NULL,NULL),
              ('same-owner','owner','BTC-USDT-SWAP','ERROR',NULL,NULL),
              ('other','other','BTC-USDT-SWAP','STOPPED','still-active',NULL),
              ('other-symbol','owner','ETH-USDT-SWAP','RUNNING','eth-active',NULL)
            """);
        var realRepository = new QuantLiveRepository(db, json, mock(QuantLiveSchema.class));
        Instant confirmedAt = Instant.parse("2026-10-18T00:00:00Z");
        assertThrows(ResponseStatusException.class,
                () -> realRepository.confirmFlat("owner", "BTC-USDT-SWAP", List.of("selected"), confirmedAt));
        assertThrows(ResponseStatusException.class,
                () -> realRepository.confirmFlat("owner", "BTC-USDT-SWAP", List.of("other"), confirmedAt));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM quant_live_session WHERE flat_reconciled_at IS NOT NULL", Integer.class));

        db.update("UPDATE quant_live_session SET active_key=NULL WHERE session_id='other'");
        assertThrows(ResponseStatusException.class,
                () -> realRepository.confirmFlat("owner", "BTC-USDT-SWAP", List.of("other"), confirmedAt));
        realRepository.confirmFlat("owner", "BTC-USDT-SWAP", List.of("selected"), confirmedAt);
        assertEquals(List.of("selected"), db.queryForList(
                "SELECT session_id FROM quant_live_session WHERE flat_reconciled_at IS NOT NULL", String.class));
    }

    private QuantLiveModels.Session session(String status) {
        Instant now = Instant.parse("2026-10-18T00:00:00Z");
        return new QuantLiveModels.Session(UUID.randomUUID().toString(), UUID.randomUUID().toString(), "double-ma", "双均线",
                "BTC-USDT-SWAP", "15m", json.createObjectNode(), BigDecimal.ONE, new BigDecimal("0.1"), status, "STOPPED",
                now, now, null, null, "", json.createObjectNode());
    }
}
