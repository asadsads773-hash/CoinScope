package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public class QuantEmergencyService {
    private static final String ALERT_FINGERPRINT = "PROTECTION_ACTIVE|ACCOUNT";
    private static final Set<String> CANCELLED_ORDER_STATUSES = Set.of("CANCELLED");
    private final QuantLiveService live;
    private final QuantLiveRepository repository;
    private final OkxTradingGateway gateway;
    private final ObjectMapper mapper;
    private final OkxTradingEnvironment environment;
    private final Clock clock;

    QuantEmergencyService(QuantLiveService live, QuantLiveRepository repository, OkxTradingGateway gateway,
            ObjectMapper mapper, OkxTradingEnvironment environment, Clock clock) {
        this.live = live;
        this.repository = repository;
        this.gateway = gateway;
        this.mapper = mapper;
        this.environment = environment;
        this.clock = clock;
    }

    public ObjectNode status(String rawAccount) {
        String account = account(rawAccount);
        QuantLiveRepository.ProtectionState state = repository.protection(account);
        ObjectNode result = mapper.createObjectNode().put("environment", environment.name()).put("accountId", account)
                .put("at", clock.millis()).put("active", state.active()).put("reason", state.reason())
                .put("reduceOnlyAllowed", true).put("pendingReconcile", state.pendingReconcile());
        result.set("pendingReconciliation", pendingOrders(account, state));
        numberOrNull(result, "triggeredAt", state.triggeredAt());
        numberOrNull(result, "resumedAt", state.resumedAt());
        numberOrNull(result, "updatedAt", state.updatedAt());
        result.put("triggeredBy", state.triggeredBy()).put("resumedBy", state.resumedBy());
        result.put("previewId", state.previewId()).put("stateDigest", state.stateDigest());
        result.set("scope", state.scope() == null ? mapper.createObjectNode() : state.scope());
        result.set("lastResult", state.lastResult() == null ? mapper.nullNode() : state.lastResult());
        return result;
    }

    public ObjectNode preview(String rawAccount, JsonNode input) {
        String account = account(rawAccount);
        String reason = reason(input);
        Set<String> scope = scope(input, account);
        live.executionLock().lock();
        try {
            Instant now = clock.instant(), expiresAt = now.plusSeconds(120);
            ObjectNode payload = previewState(account, scope, reason, now);
            String previewId = UUID.randomUUID().toString();
            payload.put("previewId", previewId).put("createdAt", now.toEpochMilli())
                    .put("expiresAt", expiresAt.toEpochMilli()).put("pendingReconcile", false)
                    .putArray("pendingReconciliation");
            repository.saveActionPreview(new QuantLiveRepository.ActionPreview(previewId, "PROTECTION", account,
                    now, expiresAt, payload.path("stateDigest").asText(), payload.deepCopy(), null, null));
            return payload;
        } finally {
            live.executionLock().unlock();
        }
    }

    public ObjectNode confirm(String rawAccount, JsonNode input, String actor) {
        String account = account(rawAccount);
        if (!input.path("confirm").isBoolean() || !input.path("confirm").asBoolean()) {
            throw bad("请确认启用紧急风险保护。");
        }
        if (environment == OkxTradingEnvironment.REAL
                && (!input.path("confirmReal").isBoolean() || !input.path("confirmReal").asBoolean())) {
            throw bad("实盘紧急风险保护需要独立确认。");
        }
        String previewId = previewId(input.path("previewId"));
        String reason = reason(input);
        live.executionLock().lock();
        try {
            QuantLiveRepository.ActionPreview stored = repository.actionPreview(account, previewId, "PROTECTION")
                    .orElseThrow(() -> conflict("保护预览不存在或不属于当前账户，请重新预览。"));
            if (stored.result() != null && stored.consumedAt() != null) {
                ensureProtectionAlert(account, stored.result().path("reason").asText(reason),
                        stored.result().path("scope"), clock.instant());
                return (ObjectNode) stored.result().deepCopy();
            }
            Instant now = clock.instant();
            if (now.isAfter(stored.expiresAt())) throw conflict("保护预览已过期，请重新读取当前范围后确认。");
            ObjectNode current = previewState(account, scopeValues(stored.payload().path("scope"), account), reason, now);
            if (!current.path("stateDigest").asText().equals(stored.stateDigest())) {
                throw conflict("预览后保护范围已变化，请重新预览后再确认。");
            }
            JsonNode scope = current.path("scope");
            repository.activateProtection(account, reason, scope, previewId, stored.stateDigest(), actor,
                    true, null, now);
            ensureProtectionAlert(account, reason, scope, now);
            List<QuantLiveRepository.AccountOwned> opening = openingOrders(current);
            ArrayNode cancellations = mapper.createArrayNode();
            ArrayNode pendingOrders = mapper.createArrayNode();
            boolean pending = false;
            for (QuantLiveRepository.AccountOwned item : opening) {
                ObjectNode result = cancellations.addObject().put("clientOrderId", item.clientOrderId())
                        .put("instId", item.instId());
                if (item.order() != null) {
                    result.put("exchangeOrderId", item.order().path("orderId").asText(null));
                    if (!uncertainOrOpen(item.order())) {
                        result.put("status", "ALREADY_TERMINAL").put("orderStatus", item.order().path("status").asText());
                        continue;
                    }
                }
                try {
                    JsonNode order = gateway.cancel(item.instId(), item.clientOrderId());
                    QuantLiveModels.Session session = repository.find(account, item.sessionId()).orElseThrow();
                    repository.saveOrder(session, order);
                    result.put("exchangeOrderId", order.path("orderId").asText(null))
                            .put("status", uncertainOrOpen(order) ? "PENDING_RECONCILIATION" : "CANCELLED")
                            .put("orderStatus", order.path("status").asText());
                    pending |= uncertainOrOpen(order);
                    if (uncertainOrOpen(order)) pendingOrders.add(result.deepCopy());
                } catch (ResponseStatusException failure) {
                    if (failure.getStatusCode().value() == 404) {
                        repository.recordTimeout(repository.find(account, item.sessionId()).orElseThrow(),
                                item.clientOrderId(), now);
                    }
                    result.put("status", "PENDING_RECONCILIATION").put("reason",
                            failure.getReason() == null ? "撤单结果尚未确认，仍保留待核对。" : failure.getReason());
                    pendingOrders.add(result.deepCopy());
                    pending = true;
                } catch (RuntimeException failure) {
                    result.put("status", "PENDING_RECONCILIATION").put("reason", "撤单结果尚未确认。");
                    pendingOrders.add(result.deepCopy());
                    pending = true;
                }
            }
            ObjectNode result = mapper.createObjectNode().put("previewId", previewId)
                    .put("environment", environment.name()).put("accountId", account).put("active", true)
                    .put("reason", reason).put("triggeredAt", now.toEpochMilli())
                    .put("stateDigest", stored.stateDigest()).put("pendingReconcile", pending)
                    .put("reduceOnlyAllowed", true)
                    .put("message", pending ? "保护已启用；部分撤单等待复核，减仓与平仓通道保持开放。"
                            : "保护已启用；范围内策略开仓委托已撤销，减仓与平仓通道保持开放。");
            result.set("scope", scope);
            result.set("cancellations", cancellations);
            result.set("pendingReconciliation", pendingOrders);
            result.set("manualOrdersExcluded", current.path("manualOrdersExcluded"));
            repository.activateProtection(account, reason, scope, previewId, stored.stateDigest(), actor,
                    pending, result, clock.instant());
            if (!repository.completeActionPreview(account, previewId, "PROTECTION", result, clock.instant())) {
                return repository.actionPreview(account, previewId, "PROTECTION")
                        .filter(item -> item.result() != null)
                        .map(item -> (ObjectNode) item.result().deepCopy())
                        .orElseThrow(() -> conflict("保护确认正在处理中，请刷新状态。"));
            }
            return result;
        } finally {
            live.executionLock().unlock();
        }
    }

    public ObjectNode resume(String rawAccount, JsonNode input, String actor) {
        String account = account(rawAccount);
        if (!input.path("confirmResume").isBoolean() || !input.path("confirmResume").asBoolean()) {
            throw bad("请确认已经人工复核并恢复新增风险。");
        }
        if (environment == OkxTradingEnvironment.REAL
                && (!input.path("confirmReal").isBoolean() || !input.path("confirmReal").asBoolean())) {
            throw bad("恢复实盘新增风险需要独立确认。");
        }
        live.executionLock().lock();
        try {
            QuantLiveRepository.ProtectionState control = repository.protection(account);
            if (!control.active()) return status(account);
            Set<String> scope = scopeValues(control.scope(), account);
            Set<String> unresolved = new LinkedHashSet<>();
            for (QuantLiveRepository.AccountOwned item : repository.accountOwned(account)) {
                if (!scope.contains(normalizeInst(item.instId())) || !openingIntent(item)) continue;
                if (cancelled(item.order())) continue;
                try {
                    JsonNode order = item.order() == null
                            ? gateway.order(item.instId(), item.clientOrderId()) : item.order();
                    if (!cancelled(order)) {
                        order = gateway.cancel(item.instId(), item.clientOrderId());
                        repository.saveOrder(repository.find(account, item.sessionId()).orElseThrow(), order);
                    } else if (item.order() == null) {
                        repository.saveOrder(repository.find(account, item.sessionId()).orElseThrow(), order);
                    }
                    if (!cancelled(order)) unresolved.add(item.clientOrderId());
                } catch (ResponseStatusException failure) {
                    if (failure.getStatusCode().value() == 404) {
                        repository.recordTimeout(repository.find(account, item.sessionId()).orElseThrow(),
                                item.clientOrderId(), clock.instant());
                    }
                    unresolved.add(item.clientOrderId());
                } catch (RuntimeException failure) {
                    unresolved.add(item.clientOrderId());
                }
            }
            if (!unresolved.isEmpty()) {
                throw conflict("仍有未确认的开仓委托撤单：" + String.join("、", unresolved)
                        + "。核对交易所后重试恢复。");
            }
            Instant now = clock.instant();
            ObjectNode result = mapper.createObjectNode().put("environment", environment.name())
                    .put("accountId", account).put("active", false).put("resumedAt", now.toEpochMilli())
                    .put("resumedBy", actor).put("reduceOnlyAllowed", true).put("newRiskAllowed", true)
                    .put("pendingReconcile", false);
            result.putArray("pendingReconciliation");
            repository.resumeProtection(account, actor, result, now);
            repository.activeAlert(account, ALERT_FINGERPRINT).ifPresent(alert ->
                    repository.resolveAlert(alert.id(), now));
            return result;
        } finally {
            live.executionLock().unlock();
        }
    }

    private ObjectNode previewState(String account, Set<String> scope, String reason, Instant now) {
        QuantLiveModels.State state = live.state(account);
        Map<String, QuantLiveModels.SessionData> sessions = new LinkedHashMap<>();
        state.sessions().forEach(item -> sessions.put(item.sessionId(), item));
        List<QuantLiveRepository.AccountOwned> accountOwned = repository.accountOwned(account);
        Set<String> allOwnedClients = new LinkedHashSet<>();
        for (QuantLiveRepository.AccountOwned item : accountOwned) {
            allOwnedClients.add(normalizeClient(item.clientOrderId()));
        }
        List<QuantLiveRepository.AccountOwned> owned = new ArrayList<>();
        for (QuantLiveRepository.AccountOwned item : accountOwned) {
            if (scope.contains(normalizeInst(item.instId()))) owned.add(item);
        }
        owned.sort(Comparator.comparing(QuantEmergencyService::ownedOrderKey));
        ArrayNode affected = mapper.createArrayNode();
        ArrayNode opening = mapper.createArrayNode();
        ArrayNode reduceOnly = mapper.createArrayNode();
        Map<String, BigDecimal> openingBySession = new LinkedHashMap<>(), reduceBySession = new LinkedHashMap<>();
        for (QuantLiveRepository.AccountOwned item : owned) {
            JsonNode view = item.order() != null ? item.order() : item.intent();
            if (view == null) view = mapper.createObjectNode().put("clientOrderId", item.clientOrderId())
                    .put("instId", item.instId()).put("status", "UNKNOWN").put("direction", "UNKNOWN");
            if (!cancelled(item.order())) {
                ObjectNode order = mapper.createObjectNode().put("clientOrderId", item.clientOrderId())
                        .put("sessionId", item.sessionId()).put("instId", item.instId())
                        .put("exchangeOrderId", view.path("orderId").asText(null))
                        .put("status", item.order() == null ? "SUBMITTING" : view.path("status").asText("UNKNOWN"))
                        .put("direction", orderDirection(view))
                        .put("reduceOnly", reduceOnly(item, view))
                        .put("offset", view.path("offset").asText(null))
                        .put("posSide", view.path("posSide").asText(null))
                        .put("volume", view.path("volume").asText(null))
                        .put("traded", view.path("traded").asText("0"))
                        .put("price", view.path("price").asText(null))
                        .put("updatedAt", view.path("updatedAt").asText(null));
                if (reduceOnly(item, view)) {
                    reduceOnly.add(order);
                    reduceBySession.merge(item.sessionId(), BigDecimal.ONE, BigDecimal::add);
                } else if (openingIntent(item)) {
                    opening.add(order);
                    openingBySession.merge(item.sessionId(), BigDecimal.ONE, BigDecimal::add);
                }
            }
        }
        List<QuantLiveModels.SessionData> scopedSessions = new ArrayList<>();
        for (QuantLiveModels.SessionData session : sessions.values()) {
            if (scope.contains(normalizeInst(session.instId()))) scopedSessions.add(session);
        }
        scopedSessions.sort(Comparator.comparing(QuantEmergencyService::sessionKey));
        for (QuantLiveModels.SessionData session : scopedSessions) {
            BigDecimal managed = session.reconciliation() == null ? null
                    : session.reconciliation().sessionManagedNetContracts();
            affected.addObject().put("sessionId", session.sessionId()).put("instId", session.instId())
                    .put("status", session.status()).put("managedPosition", managed)
                    .put("openingOrders", openingBySession.getOrDefault(session.sessionId(), BigDecimal.ZERO).intValue())
                    .put("reduceOnlyOrders", reduceBySession.getOrDefault(session.sessionId(), BigDecimal.ZERO).intValue());
        }
        List<JsonNode> manualItems = new ArrayList<>();
        for (JsonNode order : state.exchange().path("orders")) {
            String status = upper(order, "status");
            if ((open(order) || Set.of("UNKNOWN", "NEEDS_RECONCILIATION").contains(status))
                    && !allOwnedClients.contains(normalizeClient(order.path("clientOrderId").asText()))) {
                manualItems.add(order);
            }
        }
        manualItems.sort(Comparator.comparing(QuantEmergencyService::manualOrderKey));
        ArrayNode manual = mapper.createArrayNode();
        manualItems.forEach(order -> manual.add(order.deepCopy()));
        ObjectNode payload = mapper.createObjectNode().put("environment", environment.name()).put("accountId", account)
                .put("reason", reason).put("alreadyActive", repository.protection(account).active())
                .put("reduceOnlyAllowed", true).put("readAt", now.toEpochMilli());
        payload.set("accountState", mapper.createObjectNode()
                .put("equity", decimal(state.exchange().path("account").path("equity")))
                .put("available", decimal(state.exchange().path("account").path("available")))
                .put("frozen", decimal(state.exchange().path("account").path("frozen"))));
        JsonNode connection = state.connection();
        payload.set("exchangeConnection", mapper.createObjectNode()
                .put("connected", connection.path("connected").asBoolean(false))
                .put("environment", connection.path("environment").asText(null))
                .put("message", connection.path("message").asText("")));
        List<JsonNode> scopedPositions = new ArrayList<>();
        for (JsonNode position : state.exchange().path("positions")) {
            if (scope.contains(normalizeInst(position.path("instId").asText()))) scopedPositions.add(position);
        }
        scopedPositions.sort(Comparator.comparing(QuantEmergencyService::positionKey));
        ArrayNode positions = payload.putArray("positions");
        scopedPositions.forEach(position -> positions.add(position.deepCopy()));
        ArrayNode scopes = payload.putArray("scope");
        scope.stream().map(QuantEmergencyService::normalizeInst).sorted().forEach(scopes::add);
        payload.set("affectedSessions", affected);
        payload.set("openingOrders", opening);
        payload.set("reduceOnlyOrders", reduceOnly);
        payload.set("manualOrdersExcluded", manual);
        payload.put("stateDigest", sha256(canonicalScope(payload).toString()));
        return payload;
    }

    private List<QuantLiveRepository.AccountOwned> openingOrders(ObjectNode preview) {
        Map<String, QuantLiveRepository.AccountOwned> owned = new LinkedHashMap<>();
        for (QuantLiveRepository.AccountOwned item : repository.accountOwned(preview.path("accountId").asText())) {
            owned.put(normalizeClient(item.clientOrderId()), item);
        }
        List<QuantLiveRepository.AccountOwned> result = new ArrayList<>();
        for (JsonNode order : preview.path("openingOrders")) {
            QuantLiveRepository.AccountOwned item = owned.remove(normalizeClient(order.path("clientOrderId").asText()));
            if (item != null) result.add(item);
        }
        return result;
    }

    private ObjectNode canonicalScope(ObjectNode payload) {
        ObjectNode canonical = mapper.createObjectNode();
        canonical.put("environment", upper(payload, "environment"));
        canonical.put("accountId", lower(payload, "accountId"));
        ArrayNode scopes = canonical.putArray("scope");
        List<String> orderedScopes = new ArrayList<>();
        for (JsonNode value : payload.path("scope")) orderedScopes.add(normalizeInst(value.asText()));
        orderedScopes.sort(Comparator.nullsFirst(Comparator.naturalOrder()));
        orderedScopes.forEach(scopes::add);
        ArrayNode positions = canonical.putArray("positions");
        for (JsonNode position : payload.path("positions")) {
            positions.addObject()
                    .put("instId", upper(position, "instId"))
                    .put("posSide", lower(position, "posSide"))
                    .put("direction", positionDirection(position))
                    .put("volume", decimalText(position, "volume"))
                    .put("marginMode", lower(position, "marginMode"));
        }
        ArrayNode sessions = canonical.putArray("affectedSessions");
        for (JsonNode session : payload.path("affectedSessions")) {
            sessions.addObject()
                    .put("sessionId", lower(session, "sessionId"))
                    .put("instId", upper(session, "instId"))
                    .put("status", upper(session, "status"))
                    .put("managedPosition", decimalText(session, "managedPosition"));
        }
        canonical.set("openingOrders", canonicalOwnedOrders(payload.path("openingOrders"), true));
        canonical.set("reduceOnlyOrders", canonicalOwnedOrders(payload.path("reduceOnlyOrders"), false));
        ArrayNode manual = canonical.putArray("manualOrdersExcluded");
        for (JsonNode order : payload.path("manualOrdersExcluded")) {
            manual.addObject()
                    .put("clientOrderId", lower(order, "clientOrderId"))
                    .put("exchangeOrderId", lower(order, "orderId"))
                    .put("instId", upper(order, "instId"))
                    .put("direction", orderDirection(order))
                    .put("reduceOnly", order.path("reduceOnly").asBoolean(false))
                    .put("offset", upper(order, "offset"))
                    .put("posSide", lower(order, "posSide"));
        }
        return canonical;
    }

    private ArrayNode canonicalOwnedOrders(JsonNode orders, boolean cancelledScope) {
        ArrayNode result = mapper.createArrayNode();
        for (JsonNode order : orders) {
            ObjectNode canonical = result.addObject()
                    .put("clientOrderId", lower(order, "clientOrderId"))
                    .put("exchangeOrderId", lower(order, "exchangeOrderId"))
                    .put("sessionId", lower(order, "sessionId"))
                    .put("instId", upper(order, "instId"))
                    .put("direction", orderDirection(order))
                    .put("reduceOnly", order.path("reduceOnly").asBoolean(false))
                    .put("offset", upper(order, "offset"))
                    .put("posSide", lower(order, "posSide"));
            if (cancelledScope) {
                canonical.put("status", upper(order, "status"))
                        .put("volume", decimalText(order, "volume"))
                        .put("traded", decimalText(order, "traded"));
            }
        }
        return result;
    }

    private static String positionDirection(JsonNode position) {
        String direction = upper(position, "direction");
        if (direction != null) return direction;
        BigDecimal volume = decimal(position.path("volume"));
        if (volume == null) return "UNKNOWN";
        if (volume.signum() == 0) return "FLAT";
        return volume.signum() < 0 ? "SHORT" : "LONG";
    }

    private static String orderDirection(JsonNode order) {
        String direction = upper(order, "direction");
        if (direction != null && !"UNKNOWN".equals(direction)) return direction;
        String side = lower(order, "side");
        if ("buy".equals(side)) return "LONG";
        if ("sell".equals(side)) return "SHORT";
        return direction == null ? "UNKNOWN" : direction;
    }

    private static String ownedOrderKey(QuantLiveRepository.AccountOwned item) {
        return sortable(normalizeClient(item.clientOrderId())) + "|"
                + sortable(normalizeInst(item.instId())) + "|"
                + sortable(normalizeClient(item.sessionId())) + "|"
                + sortable(item.order() == null ? null : lower(item.order(), "orderId"));
    }

    private static String manualOrderKey(JsonNode order) {
        return sortable(lower(order, "clientOrderId")) + "|"
                + sortable(lower(order, "orderId")) + "|"
                + sortable(upper(order, "instId")) + "|"
                + sortable(orderDirection(order));
    }

    private static String sessionKey(QuantLiveModels.SessionData session) {
        return sortable(normalizeInst(session.instId())) + "|" + sortable(normalizeClient(session.sessionId()));
    }

    private static String positionKey(JsonNode position) {
        return sortable(upper(position, "instId")) + "|"
                + sortable(lower(position, "posSide")) + "|"
                + sortable(positionDirection(position));
    }

    private static boolean openingIntent(QuantLiveRepository.AccountOwned item) {
        JsonNode view = item.order() != null ? item.order() : item.intent();
        if (item.order() != null && !uncertainOrOpen(item.order())) return false;
        return !reduceOnly(item, view);
    }

    private static boolean reduceOnly(QuantLiveRepository.AccountOwned item, JsonNode view) {
        return view != null && (view.path("reduceOnly").asBoolean() || "CLOSE".equals(view.path("offset").asText()))
                || item.intent() != null && ("CLOSE".equals(item.intent().path("offset").asText())
                || item.intent().path("exchangeReduceOnly").asBoolean());
    }

    private Set<String> scope(JsonNode input, String account) {
        if (input == null || !input.has("instIds")) return scopeValues(repository.protection(account).scope(), account);
        return scopeValues(input.path("instIds"), account);
    }

    private Set<String> scopeValues(JsonNode values, String account) {
        Set<String> result = new LinkedHashSet<>();
        if (values == null || values.isNull() || values.isMissingNode()
                || values.isObject() && values.isEmpty()) {
            for (QuantLiveModels.Session session : repository.sessions(account)) {
                result.add(normalizeInst(session.instId()));
            }
            if (!result.isEmpty()) return result;
            return new LinkedHashSet<>(List.of("BTC-USDT-SWAP", "XAU-USDT-SWAP", "QQQ-USDT-SWAP", "SPY-USDT-SWAP"));
        }
        JsonNode ids = values.isArray() ? values : values.path("instIds");
        if (!ids.isArray() || ids.isEmpty() || ids.size() > 32) throw bad("保护范围应为 1 至 32 个有效永续合约。");
        for (JsonNode id : ids) {
            String instId = id.asText("").trim().toUpperCase(java.util.Locale.ROOT);
            if (!QuantInstruments.swap(instId)) throw bad("保护范围包含无效永续合约：" + instId);
            result.add(instId);
        }
        return result;
    }

    private static String reason(JsonNode input) {
        String reason = input == null ? "" : input.path("reason").asText("").trim();
        if (reason.isBlank() || reason.length() > 400) throw bad("请填写 1 至 400 字的保护原因。");
        return reason;
    }

    private static String previewId(JsonNode value) {
        if (!value.isTextual()) throw bad("请提交完整的保护预览标识。");
        try {
            String id = UUID.fromString(value.asText()).toString();
            if (!id.equalsIgnoreCase(value.asText())) throw new IllegalArgumentException();
            return id;
        } catch (RuntimeException exception) {
            throw bad("保护预览标识无效。");
        }
    }

    private static String account(String raw) {
        try {
            String id = UUID.fromString(raw).toString();
            if (!id.equalsIgnoreCase(raw)) throw new IllegalArgumentException();
            return id;
        } catch (RuntimeException exception) {
            throw bad("账户标识必须是 UUID。");
        }
    }

    private static boolean open(JsonNode order) {
        return Set.of("SUBMITTING", "NOTTRADED", "PARTTRADED").contains(order.path("status").asText());
    }

    private static boolean cancelled(JsonNode order) {
        return order != null && CANCELLED_ORDER_STATUSES.contains(upper(order, "status"));
    }

    private static boolean uncertainOrOpen(JsonNode order) {
        return !cancelled(order);
    }

    private static BigDecimal decimal(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode() || value.asText("").isBlank()) return null;
        try { return new BigDecimal(value.asText()); }
        catch (RuntimeException ignored) { return null; }
    }

    private static String decimalText(JsonNode node, String field) {
        BigDecimal value = decimal(node == null ? null : node.path(field));
        return value == null ? null : value.stripTrailingZeros().toPlainString();
    }

    private static String upper(JsonNode node, String field) {
        String value = text(node, field);
        return value == null ? null : value.toUpperCase(Locale.ROOT);
    }

    private static String lower(JsonNode node, String field) {
        String value = text(node, field);
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }

    private static String text(JsonNode node, String field) {
        if (node == null || node.isNull() || node.isMissingNode()) return null;
        JsonNode value = node.path(field);
        if (value.isNull() || value.isMissingNode()) return null;
        String text = value.asText("").trim();
        return text.isEmpty() ? null : text;
    }

    private static String normalizeClient(String raw) {
        if (raw == null) return null;
        String value = raw.trim().toLowerCase(Locale.ROOT);
        return value.isEmpty() ? null : value;
    }

    private static String normalizeInst(String raw) {
        if (raw == null) return null;
        String value = raw.trim().toUpperCase(Locale.ROOT);
        return value.isEmpty() ? null : value;
    }

    private static String sortable(String value) {
        return value == null ? "" : value;
    }

    ArrayNode pendingOrders(String account, QuantLiveRepository.ProtectionState state) {
        ArrayNode result = mapper.createArrayNode();
        if (state == null || !state.pendingReconcile()) return result;
        if (state.lastResult() != null && state.lastResult().path("cancellations").isArray()
                && !state.lastResult().path("cancellations").isEmpty()) {
            for (JsonNode item : state.lastResult().path("cancellations")) {
                if (!Set.of("CANCELLED", "ALREADY_TERMINAL").contains(item.path("status").asText())) {
                    result.add(item.deepCopy());
                }
            }
            return result;
        }
        Set<String> scope = scopeValues(state.scope(), account);
        for (QuantLiveRepository.AccountOwned item : repository.accountOwned(account)) {
            if (!scope.contains(normalizeInst(item.instId())) || !openingIntent(item)) continue;
            if (item.order() != null && !uncertainOrOpen(item.order())) continue;
            result.addObject().put("clientOrderId", item.clientOrderId()).put("instId", item.instId())
                    .put("exchangeOrderId", item.order() == null ? null : item.order().path("orderId").asText(null))
                    .put("status", "PENDING_RECONCILIATION").put("reason", "保护触发后撤单结果尚未核实。");
            if (item.order() != null && item.order().hasNonNull("status")) {
                ((ObjectNode) result.get(result.size() - 1)).put("orderStatus", item.order().path("status").asText());
            }
        }
        return result;
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void numberOrNull(ObjectNode node, String key, Instant value) {
        if (value == null) node.putNull(key);
        else node.put(key, value.toEpochMilli());
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private void ensureProtectionAlert(String account, String reason, JsonNode scope, Instant at) {
        String message = "紧急风险保护已启用：" + reason;
        var current = repository.activeAlert(account, ALERT_FINGERPRINT).orElse(null);
        if (current != null) {
            repository.touchAlert(current.id(), at);
            return;
        }
        Long recovery = repository.lastResolvedAlert(account, ALERT_FINGERPRINT).orElse(-1L);
        repository.insertAlert(account, ALERT_FINGERPRINT, "PROTECTION_ACTIVE", "CRITICAL", message,
                mapper.createObjectNode().put("scope", "ACCOUNT").set("instIds", scope == null ? mapper.createArrayNode() : scope),
                at, recovery);
    }
}
