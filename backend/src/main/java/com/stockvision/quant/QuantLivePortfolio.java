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
                boolean incompatibleMargin, boolean uncertain, Set<String> absent) {
        BigDecimal own(Session session) { return positions.getOrDefault(session.sessionId(), BigDecimal.ZERO); }
        BigDecimal difference() { return actual.subtract(managed); }
        boolean hasOpposingPositions() {
            return positions.values().stream()
                    .anyMatch(position -> position.signum() != 0 && position.signum() != actual.signum());
        }
        boolean holdsOwnership(Session session) {
            return !Set.of("STOPPED", "ERROR").contains(session.status()) || own(session).signum() != 0;
        }
        boolean hasOpenOrders() {
            for (JsonNode order : snapshot.path("orders")) if (open(order)) return true;
            return false;
        }
    }

    Book refresh(String symbol, JsonNode raw) {
        ObjectNode snapshot = raw.deepCopy();
        List<Session> sessions = repository.instrumentSessions(symbol);
        Map<String, JsonNode> visible = new LinkedHashMap<>();
        Map<String, JsonNode> byClient = new LinkedHashMap<>();
        for (JsonNode order : raw.path("orders")) if (symbol.equals(order.path("instId").asText())) {
            remember(visible, byClient, order);
        }
        JsonNode pending = gateway.pendingOrders(symbol);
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
                        if (!grace) absent.add(link.clientOrderId());
                    }
                }
                order = latest(link.order(), order);
                if (order != null) {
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
        boolean exchangeFlat = true;
        boolean incompatibleMargin = false;
        for (JsonNode position : raw.path("positions")) if (symbol.equals(position.path("instId").asText())) {
            BigDecimal volume = number(position, "volume");
            actual = actual.add(volume);
            if (volume.signum() != 0) {
                exchangeFlat = false;
                incompatibleMargin |= !OKXDemoGateway.MARGIN_MODE.equals(position.path("marginMode").asText());
            }
        }
        incompatibleMargin |= visible.values().stream().anyMatch(order -> open(order)
                && !OKXDemoGateway.MARGIN_MODE.equals(order.path("marginMode").asText()));
        BigDecimal managed = positions.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        return new Book(symbol, snapshot, sessions, positions, Set.copyOf(clients), actual, managed,
                exchangeFlat, incompatibleMargin, uncertain, Set.copyOf(absent));
    }

    void requireManaged(Book book, boolean starting) {
        if (book.incompatibleMargin()) {
            String message = "此合约存在全仓或保证金模式未知的持仓或挂单，处理后才能执行逐仓策略。";
            if (starting) throw conflict(message);
            throw new com.stockvision.common.TransientReadException(message);
        }
        for (JsonNode order : book.snapshot().path("orders")) if (open(order)
                && !book.clients().contains(order.path("clientOrderId").asText())) {
            if (!starting) throw new com.stockvision.common.TransientReadException("发现手动或无归属挂单，暂停新交易并等待处理；不会自动撤销外部委托。");
            throw conflict("发现此品种的手动或无归属挂单，请先清理后启动或继续策略。");
        }
        if (book.difference().signum() != 0) {
            if (!starting) throw new com.stockvision.common.TransientReadException("OKX 净仓与成交账本尚未一致，等待核对外部持仓；不会自动接管或平仓。");
            throw conflict("此品种的 OKX 净仓与策略成交账本不一致，请先核对外部持仓。");
        }
        if (environment == OkxTradingEnvironment.DEMO && book.hasOpposingPositions()) {
            String message = "模拟策略账本含相反方向的持仓，等待核对后继续交易。";
            if (starting) throw conflict(message);
            throw new com.stockvision.common.TransientReadException(message);
        }
        if (book.uncertain()) {
            if (!starting) throw new com.stockvision.common.TransientReadException("策略委托结果尚未确认，等待交易所核对。");
            throw conflict("此品种仍有结果待确认的策略委托，请等待核对完成后重试。");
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

    boolean conflictsWithDemoOpening(Book book, JsonNode intent) {
        if (environment != OkxTradingEnvironment.DEMO || !"OPEN".equals(intent.path("offset").asText())) return false;
        String direction = intent.path("direction").asText();
        int side = "LONG".equals(direction) ? 1 : -1;
        if (book.positions().values().stream().anyMatch(position -> position.signum() == -side)) return true;
        for (JsonNode order : book.snapshot().path("orders")) {
            if (open(order) && !order.path("reduceOnly").asBoolean() && !direction.equals(order.path("direction").asText())) return true;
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
            if (open(link.order()) || terminal++ < 1000) orders.add(link.order());
        }
        result.set("orders", orders);
        ArrayNode trades = mapper.createArrayNode();
        for (JsonNode trade : result.path("trades")) if (repository.owns(session, trade.path("clientOrderId").asText())) trades.add(trade);
        result.set("trades", trades);
        return result;
    }

    ObjectNode route(Session session, JsonNode intent, Book book) {
        String client = intent.path("clientOrderId").asText();
        List<QuantLiveRepository.Owned> links = repository.links(session);
        JsonNode committed = links.stream().filter(link -> client.equals(link.clientOrderId()))
                .map(QuantLiveRepository.Owned::intent).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        if (committed != null) {
            for (String field : List.of("direction", "offset", "type", "volume", "price")) {
                JsonNode before = committed.path(field), after = intent.path(field);
                boolean equal = before.isNumber() && after.isNumber()
                        ? before.decimalValue().compareTo(after.decimalValue()) == 0 : before.equals(after);
                if (!equal) throw conflict("clientOrderId 已用于另一笔策略委托。");
            }
            return committed.deepCopy();
        }
        ObjectNode routed = intent.deepCopy();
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
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
    private static ResponseStatusException upstream(String message) { return new ResponseStatusException(HttpStatus.BAD_GATEWAY, message); }
}
