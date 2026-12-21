package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * Persistent OKX account bills and the per-environment/account incremental sync watermark.
 * Every page insert and its cursor/watermark update share one transaction.
 */
final class QuantIncomeCalendarStore {
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    static final String NEEDS_RECONCILIATION = "NEEDS_RECONCILIATION";

    record SyncState(String status, String phase, String cursor, Long windowFrom, Long windowTo,
                     Long coveredFrom, Long coveredTo, Instant lastSuccessAt, Instant lastAttemptAt,
                     String lastError, int pages, int insertedCount, int duplicateCount,
                     String runId, Instant runStartedAt, String credentialVersion) {
        static SyncState never() {
            return new SyncState("NEVER", "INCOME", null, null, null, null, null,
                    null, null, null, 0, 0, 0, null, null, null);
        }
    }

    record BillRow(String billId, long ts, LocalDate beijingDate, String type, String subType, String ccy,
                   String instType, String ctType, String instId, String mgnMode, String orderId,
                   BigDecimal pnl, BigDecimal fee, BigDecimal balanceChange, BigDecimal balance,
                   BigDecimal size, BigDecimal price, String contentHash, String rawJson) { }

    record PageOutcome(int inserted, int duplicates, int rows) { }

    record PageSpec(String runId, String phase, String cursor, String nextPhase, String nextCursor) { }

    private static final RowMapper<SyncState> STATE_MAPPER = (row, index) -> new SyncState(
            row.getString("status"), row.getString("phase"), row.getString("cursor"),
            nullableLong(row.getObject("window_from")), nullableLong(row.getObject("window_to")),
            nullableLong(row.getObject("covered_from")), nullableLong(row.getObject("covered_to")),
            instant(row.getTimestamp("last_success_at")), instant(row.getTimestamp("last_attempt_at")),
            row.getString("last_error"), row.getInt("pages"), row.getInt("inserted_count"),
            row.getInt("duplicate_count"), row.getString("run_id"), instant(row.getTimestamp("run_started_at")),
            row.getString("credential_version"));

    private static final RowMapper<BillRow> BILL_MAPPER = (row, index) -> new BillRow(
            row.getString("bill_id"), row.getLong("ts"), row.getDate("beijing_date").toLocalDate(),
            row.getString("type"), row.getString("sub_type"), row.getString("ccy"),
            row.getString("inst_type"), row.getString("ct_type"), row.getString("inst_id"),
            row.getString("mgn_mode"), row.getString("ord_id"), row.getBigDecimal("pnl"),
            row.getBigDecimal("fee"), row.getBigDecimal("bal_chg"), row.getBigDecimal("bal"),
            row.getBigDecimal("sz"), row.getBigDecimal("px"), row.getString("content_hash"),
            row.getString("raw_json"));

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate transactions;
    private final OkxTradingEnvironment environment;

    QuantIncomeCalendarStore(JdbcTemplate jdbc, ObjectMapper mapper, PlatformTransactionManager transactionManager,
                             OkxTradingEnvironment environment) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.transactions = new TransactionTemplate(transactionManager);
        this.environment = environment;
    }

    QuantIncomeCalendarStore(JdbcTemplate jdbc, ObjectMapper mapper, OkxTradingEnvironment environment) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.environment = environment;
        var dataSource = jdbc.getDataSource();
        this.transactions = dataSource == null ? null
                : new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    JdbcTemplate jdbc() {
        return jdbc;
    }

    SyncState state(String accountId) {
        List<SyncState> rows = jdbc.query("""
                SELECT * FROM quant_income_sync_state WHERE environment=? AND account_id=?
                """, STATE_MAPPER, environment.name(), accountId);
        return rows.stream().findFirst().orElse(SyncState.never());
    }

    SyncState beginOrResume(String accountId, long proposedFrom, long proposedTo, Instant now) {
        return transactions.execute(status -> {
            SyncState existing = stateForUpdate(accountId);
            if (existing == null) {
                jdbc.update("""
                        INSERT INTO quant_income_sync_state(
                            environment,account_id,status,phase,`cursor`,window_from,window_to,covered_from,covered_to,
                            last_success_at,last_attempt_at,last_error,pages,inserted_count,duplicate_count,run_id,run_started_at
                        ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, environment.name(), accountId, "RUNNING", "INCOME", null, proposedFrom, proposedTo,
                        null, null, null, time(now), null, 0, 0, 0, UUID.randomUUID().toString(), time(now));
                return state(accountId);
            }
            boolean resumable = ("RUNNING".equals(existing.status()) || "FAILED".equals(existing.status()))
                    && existing.windowFrom() != null && existing.windowTo() != null
                    && (existing.cursor() != null || existing.pages() > 0);
            if (resumable) {
                jdbc.update("""
                        UPDATE quant_income_sync_state SET status='RUNNING',last_attempt_at=?,last_error=NULL
                        WHERE environment=? AND account_id=?
                        """, time(now), environment.name(), accountId);
                return state(accountId);
            }
            jdbc.update("""
                    UPDATE quant_income_sync_state
                    SET status='RUNNING',phase='INCOME',`cursor`=NULL,window_from=?,window_to=?,pages=0,
                        inserted_count=0,duplicate_count=0,last_attempt_at=?,last_error=NULL,
                        run_id=?,run_started_at=?
                    WHERE environment=? AND account_id=?
                    """, proposedFrom, proposedTo, time(now), UUID.randomUUID().toString(), time(now),
                    environment.name(), accountId);
            return state(accountId);
        });
    }

    SyncState beginOrResumeBound(String accountId, long proposedFrom, long proposedTo, Instant now,
                                 String credentialVersion) {
        if (credentialVersion == null || !credentialVersion.matches("[0-9a-f]{64}"))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "账单同步凭证版本无效。");
        return transactions.execute(status -> {
            SyncState existing = stateForUpdate(accountId);
            if (existing == null) {
                jdbc.update("""
                        INSERT INTO quant_income_sync_state(
                            environment,account_id,status,phase,`cursor`,window_from,window_to,covered_from,covered_to,
                            last_success_at,last_attempt_at,last_error,pages,inserted_count,duplicate_count,run_id,
                            run_started_at,credential_version
                        ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, environment.name(), accountId, "RUNNING", "INCOME", null, proposedFrom, proposedTo,
                        null, null, null, time(now), null, 0, 0, 0, UUID.randomUUID().toString(), time(now),
                        credentialVersion);
                return state(accountId);
            }
            if (NEEDS_RECONCILIATION.equals(existing.status())) return existing;
            boolean persistedPages = existing.pages() > 0 || existing.cursor() != null
                    || existing.coveredFrom() != null || existing.coveredTo() != null;
            if (persistedPages && existing.credentialVersion() == null)
                return quarantine(existing, "既有账单页缺少账户与凭证版本绑定，已停止同步，需复核原流水。",
                        accountId, now);
            boolean resumable = ("RUNNING".equals(existing.status()) || "FAILED".equals(existing.status()))
                    && existing.windowFrom() != null && existing.windowTo() != null
                    && (existing.cursor() != null || existing.pages() > 0);
            if (resumable) {
                if (!credentialVersion.equals(existing.credentialVersion()))
                    return quarantine(existing, "账单同步凭证版本已变化，已停止写入并保留原游标待核对。",
                            accountId, now);
                jdbc.update("""
                        UPDATE quant_income_sync_state
                        SET status='RUNNING',last_attempt_at=?,last_error=NULL,credential_version=?
                        WHERE environment=? AND account_id=?
                        """, time(now), credentialVersion, environment.name(), accountId);
                return state(accountId);
            }
            jdbc.update("""
                    UPDATE quant_income_sync_state
                    SET status='RUNNING',phase='INCOME',`cursor`=NULL,window_from=?,window_to=?,pages=0,
                        inserted_count=0,duplicate_count=0,last_attempt_at=?,last_error=NULL,
                        run_id=?,run_started_at=?,credential_version=?
                    WHERE environment=? AND account_id=?
                    """, proposedFrom, proposedTo, time(now), UUID.randomUUID().toString(), time(now),
                    credentialVersion, environment.name(), accountId);
            return state(accountId);
        });
    }

    private SyncState quarantine(SyncState existing, String message, String accountId, Instant now) {
        jdbc.update("""
                UPDATE quant_income_sync_state
                SET status=?,last_attempt_at=?,last_error=?
                WHERE environment=? AND account_id=?
                """, NEEDS_RECONCILIATION, time(now), trim(message), environment.name(), accountId);
        return state(accountId);
    }

    PageOutcome applyPage(String accountId, String nextPhase, String nextCursor, JsonNode rows, Instant now) {
        List<BillRow> parsed = new ArrayList<>(rows.size());
        for (JsonNode row : rows) parsed.add(parse(row));
        return transactions.execute(status -> {
            SyncState current = stateForUpdate(accountId);
            if (current == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "账单同步水位不存在。");
            PageOutcome outcome = archiveParsed(accountId, parsed, now);
            int inserted = outcome.inserted(), duplicates = outcome.duplicates();
            if ("DONE".equals(nextPhase)) {
                long coveredFrom = current.coveredFrom() == null ? current.windowFrom()
                        : Math.min(current.coveredFrom(), current.windowFrom());
                long coveredTo = current.coveredTo() == null ? current.windowTo()
                        : Math.max(current.coveredTo(), current.windowTo());
                jdbc.update("""
                        UPDATE quant_income_sync_state
                        SET status='COMPLETE',phase='DONE',`cursor`=NULL,covered_from=?,covered_to=?,
                            last_success_at=?,last_attempt_at=?,last_error=NULL,pages=pages+1,
                            inserted_count=inserted_count+?,duplicate_count=duplicate_count+?
                        WHERE environment=? AND account_id=?
                        """, coveredFrom, coveredTo, time(Instant.ofEpochMilli(current.windowTo())), time(now),
                        inserted, duplicates, environment.name(), accountId);
            } else {
                jdbc.update("""
                        UPDATE quant_income_sync_state
                        SET phase=?,`cursor`=?,pages=pages+1,inserted_count=inserted_count+?,
                            duplicate_count=duplicate_count+?,last_attempt_at=?
                        WHERE environment=? AND account_id=?
                        """, nextPhase, nextCursor, inserted, duplicates, time(now), environment.name(), accountId);
            }
            return new PageOutcome(inserted, duplicates, parsed.size());
        });
    }

    PageOutcome applyPageBound(String accountId, PageSpec page, String credentialVersion,
                               JsonNode rows, Instant now) {
        if (accountId == null || !accountId.matches("[A-Za-z0-9_-]{1,128}"))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "账单同步账户归属无效。");
        if (page == null || rows == null || !rows.isArray() || rows.size() > 100)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "账单分页不合法，未写入账本。");
        if (credentialVersion == null || !credentialVersion.matches("[0-9a-f]{64}"))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "账单分页凭证版本无效，未写入账本。");
        List<BillRow> parsed = new ArrayList<>(rows.size());
        for (JsonNode row : rows) parsed.add(parse(row));
        return transactions.execute(status -> {
            SyncState current = stateForUpdate(accountId);
            if (current == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "账单同步水位不存在。");
            if (!"RUNNING".equals(current.status()) || !Objects.equals(current.runId(), page.runId())
                    || !Objects.equals(current.phase(), page.phase())
                    || !Objects.equals(current.cursor(), page.cursor())
                    || !Objects.equals(current.credentialVersion(), credentialVersion))
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "账单分页运行编号、游标或账户归属已变化，拒绝写入账本和水位。");
            if (current.windowFrom() == null || current.windowTo() == null)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "账单同步窗口不存在。");
            boolean lastPage = parsed.size() < 100;
            String expectedPhase = lastPage
                    ? ("INCOME".equals(current.phase()) ? "TRANSFER" : "DONE") : current.phase();
            if (!expectedPhase.equals(page.nextPhase()))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "账单阶段切换不合法，未写入账本。");
            if (lastPage) {
                if (page.nextCursor() != null)
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "账单末页不应保留分页游标。");
            } else {
                String lastBillId = parsed.getLast().billId();
                if (page.nextCursor() == null || !page.nextCursor().equals(lastBillId)
                        || page.nextCursor().equals(page.cursor()))
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "账单分页游标未推进，未写入账本。");
            }
            for (BillRow bill : parsed) {
                if (bill.ts() < current.windowFrom() || bill.ts() > current.windowTo())
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                            "账单分页超出本次同步窗口，未写入账本。");
            }
            PageOutcome outcome = archiveParsed(accountId, parsed, now);
            int inserted = outcome.inserted(), duplicates = outcome.duplicates();
            if ("DONE".equals(page.nextPhase())) {
                long coveredFrom = current.coveredFrom() == null ? current.windowFrom()
                        : Math.min(current.coveredFrom(), current.windowFrom());
                long coveredTo = current.coveredTo() == null ? current.windowTo()
                        : Math.max(current.coveredTo(), current.windowTo());
                jdbc.update("""
                        UPDATE quant_income_sync_state
                        SET status='COMPLETE',phase='DONE',`cursor`=NULL,covered_from=?,covered_to=?,
                            last_success_at=?,last_attempt_at=?,last_error=NULL,pages=pages+1,
                            inserted_count=inserted_count+?,duplicate_count=duplicate_count+?
                        WHERE environment=? AND account_id=? AND run_id=?
                        """, coveredFrom, coveredTo, time(now), time(now), inserted, duplicates,
                        environment.name(), accountId, page.runId());
            } else {
                jdbc.update("""
                        UPDATE quant_income_sync_state
                        SET phase=?,`cursor`=?,pages=pages+1,inserted_count=inserted_count+?,
                            duplicate_count=duplicate_count+?,last_attempt_at=?
                        WHERE environment=? AND account_id=? AND run_id=?
                        """, page.nextPhase(), page.nextCursor(), inserted, duplicates, time(now),
                        environment.name(), accountId, page.runId());
            }
            return new PageOutcome(inserted, duplicates, parsed.size());
        });
    }

    /** Archive live bills without touching the calendar sync watermark (used by item 19 offline tests). */
    PageOutcome archiveBills(String accountId, JsonNode rows, Instant now) {
        List<BillRow> parsed = new ArrayList<>(rows.size());
        for (JsonNode row : rows) parsed.add(parse(row));
        return transactions == null ? archiveParsed(accountId, parsed, now)
                : transactions.execute(status -> archiveParsed(accountId, parsed, now));
    }

    private PageOutcome archiveParsed(String accountId, List<BillRow> parsed, Instant now) {
        int inserted = 0, duplicates = 0;
        for (BillRow bill : parsed) {
            List<String> hashes = jdbc.query("""
                    SELECT content_hash FROM quant_income_bill
                    WHERE environment=? AND account_id=? AND bill_id=?
                    """, (row, index) -> row.getString("content_hash"), environment.name(), accountId, bill.billId());
            if (hashes.isEmpty()) {
                try {
                    jdbc.update("""
                        INSERT INTO quant_income_bill(
                            environment,account_id,bill_id,ts,beijing_date,type,sub_type,ccy,inst_type,ct_type,
                            inst_id,mgn_mode,ord_id,pnl,fee,bal_chg,bal,sz,px,content_hash,raw_json,
                            first_seen_at,last_seen_at
                        ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, environment.name(), accountId, bill.billId(), bill.ts(), bill.beijingDate(),
                        bill.type(), bill.subType(), bill.ccy(), bill.instType(), bill.ctType(), bill.instId(),
                        bill.mgnMode(), bill.orderId(), bill.pnl(), bill.fee(), bill.balanceChange(),
                        bill.balance(), bill.size(), bill.price(), bill.contentHash(), bill.rawJson(),
                        time(now), time(now));
                    inserted++;
                } catch (DuplicateKeyException duplicate) {
                    String raced = jdbc.queryForObject("""
                            SELECT content_hash FROM quant_income_bill
                            WHERE environment=? AND account_id=? AND bill_id=?
                            """, String.class, environment.name(), accountId, bill.billId());
                    if (!bill.contentHash().equals(raced)) throw conflict(bill.billId());
                    duplicates++;
                }
            } else if (!hashes.getFirst().equals(bill.contentHash())) {
                throw conflict(bill.billId());
            } else {
                duplicates++;
                jdbc.update("""
                        UPDATE quant_income_bill SET last_seen_at=?
                        WHERE environment=? AND account_id=? AND bill_id=?
                        """, time(now), environment.name(), accountId, bill.billId());
            }
        }
        return new PageOutcome(inserted, duplicates, parsed.size());
    }

    void completeRun(String accountId, Instant now) {
        transactions.executeWithoutResult(status -> {
            SyncState current = stateForUpdate(accountId);
            if (current == null || current.windowFrom() == null || current.windowTo() == null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "账单同步水位不存在。");
            }
            if ("COMPLETE".equals(current.status()) && "DONE".equals(current.phase())) return;
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "只有收入与划转两个阶段均完成后才能推进完整覆盖水位。");
        });
    }

    void pauseRun(String accountId, String message, Instant now) {
        jdbc.update("""
                UPDATE quant_income_sync_state SET status='RUNNING',last_attempt_at=?,last_error=?
                WHERE environment=? AND account_id=?
                """, time(now), trim(message), environment.name(), accountId);
    }

    void failRun(String accountId, String message, Instant now) {
        jdbc.update("""
                UPDATE quant_income_sync_state SET status='FAILED',last_attempt_at=?,last_error=?
                WHERE environment=? AND account_id=?
                """, time(now), trim(message), environment.name(), accountId);
    }

    boolean pauseRunBound(String accountId, String runId, String phase, String cursor,
                          String message, Instant now) {
        return updateRunBound(accountId, runId, phase, cursor, "RUNNING", message, now);
    }

    boolean failRunBound(String accountId, String runId, String phase, String cursor,
                         String message, Instant now) {
        return updateRunBound(accountId, runId, phase, cursor, "FAILED", message, now);
    }

    boolean markNeedsReconciliation(String accountId, String runId, String phase, String cursor,
                                    String message, Instant now) {
        return updateRunBound(accountId, runId, phase, cursor, NEEDS_RECONCILIATION, message, now);
    }

    private boolean updateRunBound(String accountId, String runId, String phase, String cursor,
                                   String targetStatus, String message, Instant now) {
        return Boolean.TRUE.equals(transactions.execute(status -> {
            SyncState current = stateForUpdate(accountId);
            boolean reconciling = NEEDS_RECONCILIATION.equals(targetStatus);
            boolean statusAllowed = "RUNNING".equals(current == null ? null : current.status())
                    || reconciling && current != null && "FAILED".equals(current.status());
            if (current == null || !statusAllowed
                    || !Objects.equals(current.runId(), runId)
                    || !Objects.equals(current.phase(), phase)
                    || !Objects.equals(current.cursor(), cursor))
                return false;
            jdbc.update("""
                    UPDATE quant_income_sync_state
                    SET status=?,last_attempt_at=?,last_error=?
                    WHERE environment=? AND account_id=? AND run_id=?
                    """, targetStatus, time(now), trim(message), environment.name(), accountId, runId);
            return true;
        }));
    }

    List<BillRow> bills(String accountId, long fromMs, long toMsExclusive, boolean includeRaw) {
        String columns = includeRaw
                ? "*"
                : "bill_id,ts,beijing_date,type,sub_type,ccy,inst_type,ct_type,inst_id,mgn_mode,ord_id,"
                    + "pnl,fee,bal_chg,bal,sz,px,content_hash,NULL AS raw_json";
        return jdbc.query("SELECT " + columns + """
                 FROM quant_income_bill
                 WHERE environment=? AND account_id=? AND ts>=? AND ts<?
                 ORDER BY ts,bill_id
                """, BILL_MAPPER, environment.name(), accountId, fromMs, toMsExclusive);
    }

    Optional<String> contentHash(String accountId, String billId) {
        List<String> values = jdbc.query("""
                SELECT content_hash FROM quant_income_bill
                WHERE environment=? AND account_id=? AND bill_id=?
                """, (row, index) -> row.getString("content_hash"), environment.name(), accountId, billId);
        return values.stream().findFirst();
    }

    private SyncState stateForUpdate(String accountId) {
        List<SyncState> rows = jdbc.query("""
                SELECT * FROM quant_income_sync_state WHERE environment=? AND account_id=? FOR UPDATE
                """, STATE_MAPPER, environment.name(), accountId);
        return rows.stream().findFirst().orElse(null);
    }

    private BillRow parse(JsonNode row) {
        String billId = text(row, "billId");
        if (!billId.matches("[0-9]{1,40}")) throw new ResponseStatusException(HttpStatus.CONFLICT, "账单编号无效。");
        long ts;
        try {
            ts = Long.parseLong(row.path("ts").asText());
        } catch (RuntimeException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "账单时间无效。");
        }
        String ccy = row.path("ccy").asText();
        if (!"USDT".equals(ccy)) throw new ResponseStatusException(HttpStatus.CONFLICT, "账单币种不是 USDT。");
        String type = row.path("type").asText();
        String subType = row.path("subType").asText("");
        if (type.isBlank()) throw new ResponseStatusException(HttpStatus.CONFLICT, "账单类型缺失。");
        BigDecimal pnl = optionalDecimal(row, "pnl");
        BigDecimal fee = optionalDecimal(row, "fee");
        BigDecimal balanceChange = optionalDecimal(row, "balChg");
        BigDecimal balance = optionalDecimal(row, "bal");
        BigDecimal size = optionalDecimal(row, "sz");
        BigDecimal price = optionalDecimal(row, "px");
        if ("2".equals(type)) {
            require(pnl, "成交盈亏"); require(fee, "手续费"); require(balanceChange, "余额变动");
        } else if ("8".equals(type) || List.of("173", "174").contains(subType)) {
            require(pnl, "资金费"); require(balanceChange, "余额变动");
            if (fee == null) fee = BigDecimal.ZERO;
        } else if ("1".equals(type) && List.of("11", "12").contains(subType)) {
            require(balanceChange, "划转金额");
            if (pnl == null) pnl = BigDecimal.ZERO;
            if (fee == null) fee = BigDecimal.ZERO;
        }
        String instId = row.path("instId").asText("");
        String orderId = row.path("ordId").asText("");
        String instType = row.path("instType").asText("");
        String ctType = row.path("ctType").asText("");
        String mgnMode = row.path("mgnMode").asText("");
        String raw = row.toString();
        String hash = contentHash(billId, ts, type, subType, ccy, instType, ctType, instId, mgnMode, orderId,
                pnl, fee, balanceChange, balance, size, price);
        return new BillRow(billId, ts, Instant.ofEpochMilli(ts).atZone(BEIJING).toLocalDate(), type, subType,
                ccy, instType, ctType, instId, mgnMode, orderId, pnl, fee, balanceChange, balance, size, price,
                hash, raw);
    }

    private static void require(BigDecimal value, String label) {
        if (value == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "账单缺少" + label + "。");
    }

    private static String text(JsonNode row, String key) {
        String value = row.path(key).asText("");
        if (value.isBlank()) throw new ResponseStatusException(HttpStatus.CONFLICT, "账单缺少 " + key + "。");
        return value;
    }

    private static BigDecimal optionalDecimal(JsonNode row, String key) {
        JsonNode value = row.path(key);
        if (value.isMissingNode() || value.isNull()) return null;
        String text = value.asText("").trim();
        if (text.isEmpty()) return null;
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "账单字段 " + key + " 不是有效数字。");
        }
    }

    private static String contentHash(String billId, long ts, String type, String subType, String ccy,
                                      String instType, String ctType, String instId, String mgnMode, String ordId,
                                      BigDecimal pnl, BigDecimal fee, BigDecimal balChg, BigDecimal bal,
                                      BigDecimal sz, BigDecimal px) {
        String canonical = String.join("|", billId, Long.toString(ts), type, subType, ccy, instType, ctType,
                instId, mgnMode, ordId, decimal(pnl), decimal(fee), decimal(balChg), decimal(bal), decimal(sz),
                decimal(px));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static String decimal(BigDecimal value) {
        return value == null ? "" : value.stripTrailingZeros().toPlainString();
    }

    private static ResponseStatusException conflict(String billId) {
        return new ResponseStatusException(HttpStatus.CONFLICT,
                "账单编号 " + billId + " 已存在且经济字段不一致，已停止同步并保留原流水。");
    }

    private static String trim(String value) {
        if (value == null) return null;
        return value.length() <= 500 ? value : value.substring(0, 500);
    }

    private static Long nullableLong(Object value) {
        return value == null ? null : ((Number) value).longValue();
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static Timestamp time(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }
}
