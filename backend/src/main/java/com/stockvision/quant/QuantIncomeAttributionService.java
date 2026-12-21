package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import static com.stockvision.quant.QuantLiveModels.Session;

/** Read-only attribution endpoint: item 18 bill ledger -> fill -> order -> strategy instance -> frozen version. */
@Service
public class QuantIncomeAttributionService {
    private final QuantIncomeService income;
    private final QuantLiveRepository repository;
    private final QuantIncomeAttributionStore store;
    private final OkxTradingGateway gateway;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final OkxTradingEnvironment environment;
    private final QuantIncomeCalendarStore ledger;

    @Autowired
    QuantIncomeAttributionService(@Qualifier("quantIncomeService") QuantIncomeService income,
                                  @Qualifier("quantLiveRepository") QuantLiveRepository repository,
                                  JdbcTemplate jdbc, OKXDemoGateway gateway, ObjectMapper mapper) {
        this(income, repository, jdbc, gateway, mapper, Clock.systemUTC(), OkxTradingEnvironment.DEMO);
    }

    QuantIncomeAttributionService(QuantIncomeService income, QuantLiveRepository repository,
                                  JdbcTemplate jdbc, OkxTradingGateway gateway, ObjectMapper mapper,
                                  Clock clock, OkxTradingEnvironment environment) {
        this.income = income;
        this.repository = repository;
        this.ledger = new QuantIncomeCalendarStore(jdbc, mapper, environment);
        this.store = new QuantIncomeAttributionStore(jdbc, mapper, environment);
        this.gateway = gateway;
        this.mapper = mapper;
        this.clock = clock;
        this.environment = environment;
    }

    public synchronized JsonNode attribution(String accountId) {
        if (accountId == null || accountId.isBlank())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少账户标识，不能读取盈利来源归因。");
        long revisionBeforeRead = gateway.accountRevision();
        String uidBeforeRead = gateway.stableAccountId();
        QuantIncomeService.AttributionInput input = income.attributionInput();
        if (revisionBeforeRead != gateway.accountRevision())
            throw identityConflict("读取账单或成交期间凭证已变更，已停止归档。");
        if (!input.complete()) return unavailable(input, "盈利来源暂不归因，收益账单或成交历史未完整读取。");
        Instant computedAt = clock.instant();
        VerifiedIdentity identity = verifyIdentity(revisionBeforeRead, uidBeforeRead);
        String ledgerAccount = identity.accountUid();
        Instant windowFrom = Instant.parse(input.from());
        Instant windowAsOf = Instant.ofEpochMilli(input.asOfMillis());
        try {
            var rows = mapper.createArrayNode();
            input.billRows().forEach(rows::add);
            requireSameIdentity(identity);
            ledger.archiveBills(ledgerAccount, rows, computedAt);
            List<QuantIncomeAttribution.BillRow> bills = ledger.bills(ledgerAccount,
                            windowFrom.toEpochMilli(), input.asOfMillis() + 1, false).stream()
                    .map(bill -> new QuantIncomeAttribution.BillRow(bill.billId(), bill.ts(), bill.instId(),
                            bill.orderId(), "", bill.mgnMode(), bill.subType(), "2".equals(bill.type()),
                            "8".equals(bill.type()), bill.pnl(), bill.fee(), bill.balanceChange(),
                            bill.price(), bill.size()))
                    .toList();
            List<QuantIncomeAttribution.Instance> instances = new ArrayList<>();
            List<QuantIncomeAttribution.OrderLink> links = new ArrayList<>();
            List<QuantIncomeAttribution.PositionBasis> positionBases = new ArrayList<>();
            for (Session session : repository.incomeSessions(accountId)) {
                QuantIncomeAttributionStore.Version version = store.freeze(session);
                BigDecimal managed = BigDecimal.ZERO;
                for (QuantLiveRepository.Owned owned : repository.links(session)) {
                    JsonNode order = owned.order();
                    String orderId = order == null ? "" : order.path("orderId").asText("");
                    if (!orderId.isBlank() || owned.clientOrderId() != null)
                        links.add(new QuantIncomeAttribution.OrderLink(orderId, owned.clientOrderId(),
                                session.sessionId()));
                    if (session.flatReconciledAt() != null || order == null) continue;
                    JsonNode traded = order.path("traded");
                    if (!traded.isNumber() || traded.decimalValue().signum() < 0) continue;
                    switch (order.path("direction").asText()) {
                        case "LONG" -> managed = managed.add(traded.decimalValue());
                        case "SHORT" -> managed = managed.subtract(traded.decimalValue());
                        default -> { }
                    }
                }
                instances.add(new QuantIncomeAttribution.Instance(session.sessionId(), session.accountId(),
                        session.templateId(), session.strategyName(), session.instId(), session.bar(),
                        version.parametersDigest(), version.versionId(), version.frozenAt(), managed,
                        session.flatReconciledAt() != null));
                Instant replayAt = null;
                String replaySource = "POSITION_EVIDENCE_UNAVAILABLE";
                if (session.createdAt() != null && !session.createdAt().isBefore(windowFrom)) {
                    replayAt = session.createdAt();
                    replaySource = "SESSION_CREATED_AT";
                } else if (session.flatReconciledAt() != null
                        && !session.flatReconciledAt().isBefore(windowFrom)) {
                    replayAt = session.flatReconciledAt();
                    replaySource = "FLAT_RECONCILED_AT";
                }
                BigDecimal opening = replayAt == null ? null : BigDecimal.ZERO;
                positionBases.add(new QuantIncomeAttribution.PositionBasis(session.sessionId(), session.instId(),
                        replayAt, opening, opening, replayAt != null, replaySource));
            }
            requireSameIdentity(identity);
            ObjectNode report = QuantIncomeAttribution.report(mapper, (ObjectNode) incomeShell(input), bills,
                    input.fills(), instances, links, positionBases, windowFrom, input.fillSetDigest(),
                    input.fillDuplicateCount(), input.fillScanComplete());
            requireSameIdentity(identity);
            report.put("accountId", ledgerAccount)
                    .put("accountIdentitySource", "OKX_ACCOUNT_CONFIG")
                    .put("credentialRevision", identity.revision());
            store.save(report, ledgerAccount, windowFrom, windowAsOf, computedAt);
            return report;
        } catch (IllegalStateException conflict) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "盈利来源归因数据不完整或存在冲突，暂不显示金额。", conflict);
        }
    }

    private ObjectNode incomeShell(QuantIncomeService.AttributionInput input) {
        ObjectNode account = mapper.createObjectNode().put("currency", "USDT").put("environment", input.environment())
                .put("from", input.from()).put("asOf", input.asOf()).put("asOfMillis", input.asOfMillis())
                .put("complete", true).put("netRealizedPnl", input.netRealizedPnl())
                .put("grossRealizedPnl", input.grossRealizedPnl()).put("tradingFees", input.tradingFees())
                .put("fundingPnl", input.fundingPnl());
        account.putObject("reconciliation").put("billSetDigest", input.billSetDigest());
        return account;
    }

    private ObjectNode unavailable(QuantIncomeService.AttributionInput input, String message) {
        return mapper.createObjectNode().put("currency", "USDT").put("scope", "INCOME_ATTRIBUTION_7D")
                .put("environment", input.environment()).put("from", input.from()).put("asOf", input.asOf())
                .put("asOfMillis", input.asOfMillis()).put("complete", false)
                .put("message", input.message() == null || input.message().isBlank() ? message : input.message());
    }

    private record VerifiedIdentity(String accountUid, long revision) { }

    private VerifiedIdentity verifyIdentity(long revisionAtStart, String uidAtStart) {
        if (!gateway.configured())
            throw identityConflict("未配置可验证的只读凭证，盈利来源归因不可用。");
        if (revisionAtStart != gateway.accountRevision())
            throw identityConflict("读取账单或成交期间凭证已变更，已停止归档。");
        try {
            gateway.state();
        } catch (RuntimeException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "账单读入后无法重新核验交易所账户身份，已停止归档。", exception);
        }
        if (revisionAtStart != gateway.accountRevision())
            throw identityConflict("重新核验交易所账户身份期间凭证已变更，已停止归档。");
        String uid = gateway.stableAccountId();
        if (!trustedUid(uid))
            throw identityConflict("尚未取得可信的交易所结算账户 UID，已停止归档。");
        if (trustedUid(uidAtStart) && !uid.equals(uidAtStart))
            throw identityConflict("账单读入前后交易所账户 UID 不一致，已停止归档。");
        return new VerifiedIdentity(uid, revisionAtStart);
    }

    private void requireSameIdentity(VerifiedIdentity identity) {
        if (identity.revision() != gateway.accountRevision()
                || !identity.accountUid().equals(gateway.stableAccountId()))
            throw identityConflict("归档前凭证或交易所账户 UID 已变更，已停止写入。");
    }

    private static boolean trustedUid(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,64}");
    }

    private static ResponseStatusException identityConflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
