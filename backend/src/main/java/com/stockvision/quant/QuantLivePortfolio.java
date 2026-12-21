package com.stockvision.quant;

import static com.stockvision.quant.QuantLiveModels.Session;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Durable strategy sub-ledgers over one exchange net account; no broker positions are assigned to a sibling. */
final class QuantLivePortfolio {
    private final QuantLiveRepository repository;
    private final OkxTradingGateway gateway;
    private final OkxTradingEnvironment environment;
    private final ObjectMapper mapper;
    private final Clock clock;

    QuantLivePortfolio(QuantLiveRepository repository, OKXDemoGateway gateway, ObjectMapper mapper, Clock clock) {
        this(repository, gateway, mapper, clock, OkxTradingEnvironment.DEMO);
    }

    QuantLivePortfolio(QuantLiveRepository repository, OkxTradingGateway gateway, ObjectMapper mapper, Clock clock,
                       OkxTradingEnvironment environment) {
        this.repository = repository; this.gateway = gateway; this.mapper = mapper; this.clock = clock;
        this.environment = environment;
    }
    record Book(String symbol, ObjectNode snapshot, List<Session> sessions, Map<String, BigDecimal> positions,
                Set<String> clients, BigDecimal actual, BigDecimal managed, boolean exchangeFlat,
                boolean incompatibleMargin, boolean uncertain, Set<String> absent, boolean hedge, BigDecimal actualLong) {
        BigDecimal own(Session session) { return positions.getOrDefault(session.sessionId(), BigDecimal.ZERO); }
        BigDecimal difference() { return actual.subtract(managed); }
        boolean mismatch() {
            if (difference().signum()!=0) return true;
            return hedge && actualLong.compareTo(positions.values().stream().filter(p -> p.signum()>0)
                    .reduce(BigDecimal.ZERO,BigDecimal::add))!=0;
        }
        boolean hasOpposingPositions() {
            if (hedge) return false;
            return positions.values().stream()
                    .anyMatch(position -> position.signum() != 0 && position.signum() != actual.signum());
        }
        boolean holdsOwnership(Session session) {
            return !Set.of("STOPPED", "ERROR").contains(session.status()) || own(session).signum() != 0;
        }
        boolean hasOpenOrders() {
            for (JsonNode order : snapshot.path("orders")) if (open(order) || needsReconciliation(order)) return true;
            return false;
        }
        boolean hasReconciliation() {
            for (JsonNode order : snapshot.path("orders")) if ("NEEDS_RECONCILIATION".equals(order.path("status").asText())) return true;
            return false;
        }
    }

    Book refresh(String symbol, JsonNode raw) {
        return refresh(symbol, raw, () -> gateway.pendingOrders(symbol));
    }

    Book refresh(String symbol, JsonNode raw, java.util.function.Supplier<JsonNode> readPending) {
        ObjectNode snapshot = raw.deepCopy();
        boolean hedge = environment == OkxTradingEnvironment.DEMO
                && "long_short_mode".equals(raw.path("connection").path("posMode").asText());
        if (hedge && (!raw.path("positions").isArray() || !raw.path("orders").isArray()))
            throw upstream("双向仓位或订单数据不完整。");
        List<Session> sessions = repository.instrumentSessions(symbol);
        Map<String, JsonNode> visible = new LinkedHashMap<>();
        Map<String, JsonNode> byClient = new LinkedHashMap<>();
        for (JsonNode order : raw.path("orders")) if (symbol.equals(order.path("instId").asText())) {
            remember(visible, byClient, order);
        }
        JsonNode pending = readPending.get();
        if (pending == null || !pending.isArray()) throw upstream("交易服务返回无效挂单列表。");
        for (JsonNode order : pending) {
            remember(visible, byClient, order);
        }
        Map<String, BigDecimal> positions = new LinkedHashMap<>();
        java.util.Set<String> clients = new java.util.HashSet<>();
        java.util.Set<String> absent = new java.util.HashSet<>();
        boolean uncertain = false;
        for (Session session : sessions) {
            if (session.flatReconciledAt() != null) continue;
            BigDecimal net = BigDecimal.ZERO;
            for (QuantLiveRepository.Owned link : repository.links(session)) {
                clients.add(link.clientOrderId());
                JsonNode order = byClient.get(link.clientOrderId());
                if (order == null && (link.order() == null || open(link.order()))) {
try { order = link.order() != null && link.order().path("eventChild").asBoolean()
                            ? gateway.eventChild(symbol, link.order().path("orderId").asText(), link.clientOrderId())
                            : gateway.order(symbol, link.clientOrderId()); }
                    catch (ResponseStatusException exception) {
                        if (exception.getStatusCode().value() != 404) throw exception;
                        boolean grace = link.lastAttemptAt() == null || clock.instant().isBefore(link.lastAttemptAt().plusSeconds(10));
                        uncertain |= grace;
                        if (!grace) {
                            absent.add(link.clientOrderId());
                            repository.recordTimeout(session, link.clientOrderId(), clock.instant());
                        }
                    }
                }
                order = latest(link.order(), order);
                if (order != null) {
                    if (hedge && link.intent()!=null && link.intent().has("posSide")
                            && !link.intent().path("posSide").asText().equals(order.path("posSide").asText("net")))
                        throw upstream("模拟订单持仓侧与原委托不一致。");
                    repository.saveOrder(session, order);
                    remember(visible, byClient, order);
                    net = net.add(signedFill(order));
                }
            }
            positions.put(session.sessionId(), net);
        }
        ArrayNode orders = mapper.createArrayNode(); visible.values().forEach(orders::add);
        snapshot.set("orders", orders);
        BigDecimal actual = BigDecimal.ZERO;
        BigDecimal actualLong = BigDecimal.ZERO;
        boolean exchangeFlat = true;
        boolean incompatibleMargin = false;
        for (JsonNode position : raw.path("positions")) if (symbol.equals(position.path("instId").asText())) {
            BigDecimal volume = number(position, "volume");
            actual = actual.add(volume);
            if (volume.signum() != 0) {
                if (hedge && !(volume.signum()>0 ? "long":"short").equals(position.path("posSide").asText()))
                    throw upstream("双向仓位方向与数量不匹配。");
                if (volume.signum()>0) actualLong=actualLong.add(volume);
                exchangeFlat = false;
                incompatibleMargin |= !OKXDemoGateway.MARGIN_MODE.equals(position.path("marginMode").asText());
            }
        }
        incompatibleMargin |= visible.values().stream().anyMatch(order -> (open(order) || needsReconciliation(order))
                && !OKXDemoGateway.MARGIN_MODE.equals(order.path("marginMode").asText()));
        BigDecimal managed = positions.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        return new Book(symbol, snapshot, sessions, positions, Set.copyOf(clients), actual, managed,
                exchangeFlat, incompatibleMargin, uncertain, Set.copyOf(absent), hedge, actualLong);
    }

    void requireManaged(Book book, boolean starting) {
        if (book.incompatibleMargin()) {
            String message = "此合约存在全仓或保证金模式未知的持仓或挂单，处理后才能执行逐仓策略。";
            if (starting) throw conflict(message);
            throw new com.stockvision.common.TransientReadException(message);
        }
        for (JsonNode order : book.snapshot().path("orders")) if ((open(order) || needsReconciliation(order))
                && !book.clients().contains(order.path("clientOrderId").asText())) {
            if (!starting) throw new com.stockvision.common.TransientReadException("发现手动或无归属挂单，暂停新交易并等待处理；不会自动撤销外部委托。");
            throw conflict("发现此品种的手动或无归属挂单，请先清理后启动或继续策略。");
        }
        if (book.mismatch()) {
            if (book.hedge()) {
                String message="OKX 多头或空头与模拟策略账本不一致，禁止接管外部持仓。";
                if (starting) throw conflict(message);
                throw new com.stockvision.common.TransientReadException(message);
            }
            if (!starting) throw new com.stockvision.common.TransientReadException("OKX 净仓与成交账本尚未一致，等待核对外部持仓；不会自动接管或平仓。");
            throw conflict("此品种的 OKX 净仓与策略成交账本不一致，请先核对外部持仓。");
        }
        if (book.hasOpposingPositions()) {
            String message = "单向净仓策略账本含相反方向的持仓，等待核对后继续交易。";
            if (starting) throw conflict(message);
            throw new com.stockvision.common.TransientReadException(message);
        }
        if (book.uncertain() || book.hasReconciliation()) {
            if (!starting) throw new com.stockvision.common.TransientReadException("策略委托结果尚未确认或状态冲突，等待交易所核对。");
            throw conflict("此品种仍有结果待确认或状态冲突的委托，请等待核对完成后重试。");
        }
    }

    void requireExclusive(Book book, Session current) {
        boolean occupied = book.sessions().stream()
                .filter(other -> current == null || !current.sessionId().equals(other.sessionId()))
                .anyMatch(book::holdsOwnership);
        if (occupied) {
            String message = "此合约已有运行中的策略或其他策略留仓，处理后才能执行新委托。";
            if (current == null) throw conflict(message);
            throw new com.stockvision.common.TransientReadException(message);
        }
    }

    void requireStart(Book book, String templateId, String bar) {
        if (environment == OkxTradingEnvironment.REAL) {
            requireExclusive(book, null);
            if (book.hasOpenOrders()) throw conflict("此合约仍有未完成委托，请等待核对。");
            return;
        }
        if (book.sessions().stream().anyMatch(session -> session.templateId().equals(templateId)
                && session.bar().equals(bar) && book.holdsOwnership(session))) {
            throw conflict("此合约和周期已有同一模板的模拟实例或该模板留仓。");
        }
    }

    void requireExecutionAccess(Book book, Session session) {
        if (environment == OkxTradingEnvironment.REAL) requireExclusive(book, session);
    }

    boolean hasBlockingCloseOrders(Book book, Session session) {
        if (environment == OkxTradingEnvironment.REAL) return book.hasOpenOrders();
        return repository.links(session).stream().map(QuantLiveRepository.Owned::order)
                .anyMatch(order -> order != null && open(order));
    }

    boolean conflictsWithOpening(Book book, JsonNode intent) {
        if (book.hedge()) return false;
        if (!"OPEN".equals(intent.path("offset").asText())) return false;
        String direction = intent.path("direction").asText();
        int side = "LONG".equals(direction) ? 1 : -1;
        if (book.actual().signum() == -side || book.positions().values().stream().anyMatch(position -> position.signum() == -side)) return true;
        for (JsonNode order : book.snapshot().path("orders")) {
            if ((open(order) || needsReconciliation(order)) && !order.path("reduceOnly").asBoolean()
                    && !direction.equals(order.path("direction").asText())) return true;
        }
        return false;
    }
    boolean ownHedgeConflict(Session session, Book book, JsonNode intent) {
        if (!book.hedge() || !"OPEN".equals(intent.path("offset").asText())) return false;
        boolean buy="LONG".equals(intent.path("direction").asText());
        if (book.own(session).signum()==(buy?-1:1)) return true;
        for (var link : repository.links(session)) {
            JsonNode pending = link.order()==null ? link.intent() : link.order();
            if (pending!=null && !book.absent().contains(link.clientOrderId())
                    && (link.order()==null || open(link.order())) && !(buy?"long":"short").equals(pending.path("posSide").asText()))
                return true;
        }
        return false;
    }

    ObjectNode project(Session session, Book book) {
        ObjectNode result = book.snapshot().deepCopy();
        // Keep external discrepancies visible to the runtime's existing repeated-mismatch check.
        BigDecimal observed = book.own(session).add(book.difference());
        ArrayNode positions = mapper.createArrayNode();
        positions.addObject().put("instId", session.instId()).put("posSide", "net").put("volume", observed)
                .put("available", observed.abs()).put("gatewayName", environment.gatewayName());
        result.set("positions", positions);
        ArrayNode orders = mapper.createArrayNode();
        int terminal = 0;
        for (QuantLiveRepository.Owned link : repository.links(session)) {
            if (link.order() == null || book.absent().contains(link.clientOrderId())) continue;
            if (open(link.order()) || needsReconciliation(link.order()) || terminal++ < 1000) orders.add(link.order());
        }
        result.set("orders", orders);
        ArrayNode trades = mapper.createArrayNode();
        for (JsonNode trade : result.path("trades")) if (repository.owns(session, trade.path("clientOrderId").asText())) trades.add(trade);
        result.set("trades", trades);
        return result;
    }

    ObjectNode route(Session session, JsonNode intent, Book book) {
        String offset = intent.path("offset").asText();
        String direction = intent.path("direction").asText();
        if (!Set.of("OPEN", "CLOSE").contains(offset) || !Set.of("LONG", "SHORT").contains(direction))
            throw conflict("开平标志或交易方向不明确，拒绝委托。");
        if (ownHedgeConflict(session, book, intent)) throw conflict("同一实例仍有另一侧仓位或未完成委托。");
        if (conflictsWithOpening(book, intent))
            throw conflict("单向持仓下禁止用反向开仓抵消现有仓位或挂单。");
        boolean exit = "CLOSE".equals(offset);
        boolean longLeg = "LONG".equals(direction) != exit;
        String leg = book.hedge() ? (longLeg ? "long" : "short") : "net";
        BigDecimal exposure = !book.hedge() ? book.actual() : longLeg ? book.actualLong() : book.actual().subtract(book.actualLong());
        if (book.hedge() && (book.mismatch() || book.own(session).signum() == (longLeg ? -1 : 1)))
            throw conflict("同一实例不能同时持有双向仓位，请先核对本策略持仓。");
        if (exit && (book.hasOpposingPositions() || book.mismatch()
                || exposure.signum() != (longLeg ? 1 : -1)
                || number(intent, "volume").compareTo(exposure.abs()) > 0))
            throw conflict("交易所净仓与平仓方向或数量不匹配，请先核对仓位。");
        String client = intent.path("clientOrderId").asText();
        List<QuantLiveRepository.Owned> links = repository.links(session);
        JsonNode committed = links.stream().filter(link -> client.equals(link.clientOrderId()))
                .map(QuantLiveRepository.Owned::intent).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        if (committed != null) {
            if (!leg.equals(committed.path("posSide").asText("net")))
                throw conflict("原委托持仓侧已改变，禁止重发。");
            for (String field : List.of("direction", "offset", "type", "volume", "price")) {
                JsonNode before = committed.path(field), after = intent.path(field);
                boolean equal = before.isNumber() && after.isNumber()
                        ? before.decimalValue().compareTo(after.decimalValue()) == 0 : before.equals(after);
                if (!equal) throw conflict("clientOrderId 已用于另一笔策略委托。");
            }
            if ("CLOSE".equals(offset) && !committed.path("exchangeReduceOnly").asBoolean(false))
                throw conflict("原委托未标记只减仓，禁止重发。");
            return committed.deepCopy();
        }
        ObjectNode routed = intent.deepCopy();
        routed.put("posSide",leg);
        boolean close = "CLOSE".equals(intent.path("offset").asText());
        BigDecimal quantity = number(intent, "volume");
        boolean buy = "LONG".equals(intent.path("direction").asText());
        if (close) {
            BigDecimal own = book.own(session);
            BigDecimal reserved = BigDecimal.ZERO;
            for (QuantLiveRepository.Owned link : links) {
                JsonNode reservedIntent = link.intent() == null ? link.order() : link.intent();
                boolean reservesClose = reservedIntent != null && ("CLOSE".equals(reservedIntent.path("offset").asText())
                        || link.intent() == null && reservedIntent.path("reduceOnly").asBoolean());
                if (client.equals(link.clientOrderId()) || book.absent().contains(link.clientOrderId()) || !reservesClose) continue;
                if (link.order() == null || open(link.order())) {
                    BigDecimal filled = link.order() == null ? BigDecimal.ZERO : number(link.order(), "traded");
                    reserved = reserved.add(number(reservedIntent, "volume").subtract(filled).max(BigDecimal.ZERO));
                }
            }
            if (own.signum() == 0 || buy != (own.signum() < 0) || quantity.signum() <= 0
                    || quantity.compareTo(own.abs().subtract(reserved)) > 0) {
                throw conflict("平仓数量超过此策略自身可用虚拟持仓，不能平掉其他策略仓位。");
            }
        }
        routed.put("exchangeReduceOnly", close);
        repository.saveIntent(session, client, routed);
        return routed;
    }

    BigDecimal position(Session session) {
        return repository.links(session).stream().map(QuantLiveRepository.Owned::order).filter(java.util.Objects::nonNull)
                .map(QuantLivePortfolio::signedFill).reduce(BigDecimal.ZERO, BigDecimal::add);
    }
    BigDecimal positionUnits(Session session, BigDecimal contracts) {
        BigDecimal units = contracts.divide(session.unitVolume(), MathContext.DECIMAL128).stripTrailingZeros();
        return units.scale() < 0 ? units.setScale(0) : units;
    }

    private static BigDecimal signedFill(JsonNode order) {
        BigDecimal filled = number(order, "traded");
        if (filled.signum() < 0) throw upstream("策略成交数量无效。");
        return switch (order.path("direction").asText()) {
            case "LONG" -> filled; case "SHORT" -> filled.negate(); default -> throw upstream("策略成交方向无效。");
        };
    }
    private static JsonNode latest(JsonNode previous, JsonNode incoming) {
        if (previous == null) return incoming;
        if (incoming == null) return previous;
        BigDecimal before = number(previous, "traded"), after = number(incoming, "traded");
        if (before.compareTo(after) > 0 || before.compareTo(after) == 0 && !open(previous) && open(incoming)) return previous;
        return incoming;
    }
    private static void remember(Map<String, JsonNode> visible, Map<String, JsonNode> byClient, JsonNode order) {
        // Manual orders may omit clOrdId or reuse it after completion. Their exchange IDs remain distinct.
        String id = order.path("orderId").asText();
        if (id.isBlank()) throw upstream("交易服务返回缺少订单标识的委托。");
        visible.merge(id, order, QuantLivePortfolio::latest);
        String client = order.path("clientOrderId").asText();
        if (!client.isBlank()) byClient.merge(client, order, QuantLivePortfolio::latest);
    }
    private static BigDecimal number(JsonNode value, String field) {
        try { return new BigDecimal(value.path(field).asText()); }
        catch (RuntimeException exception) { throw upstream("交易账本缺少有效的 " + field + "。"); }
    }
    private static boolean open(JsonNode order) { return Set.of("SUBMITTING", "NOTTRADED", "PARTTRADED").contains(order.path("status").asText()); }
    private static boolean needsReconciliation(JsonNode order) { return "NEEDS_RECONCILIATION".equals(order.path("status").asText()); }
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
    private static ResponseStatusException upstream(String message) { return new ResponseStatusException(HttpStatus.BAD_GATEWAY, message); }
}
