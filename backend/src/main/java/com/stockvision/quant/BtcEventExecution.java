package com.stockvision.quant;

import static com.stockvision.quant.QuantLiveModels.Session;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.crypto.Candle;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.web.server.ResponseStatusException;

/** One durable demo session per breakout. Called under the shared demo execution lock. */
final class BtcEventExecution {
    static final String TEMPLATE="btc-breakout-retest";
    private final QuantLiveRepository db;
    private final QuantTradingService history;
    private final OkxTradingGateway gateway;
    private final QuantLivePortfolio portfolio;
    private final Clock clock;
    private final ObjectMapper mapper;
    private final QuantRiskGate riskGate;
    private Map<String,JsonNode> reports = Map.of();
    private boolean enabled;
    BtcEventExecution(QuantLiveRepository db, QuantTradingService history, OkxTradingGateway gateway,
                      QuantLivePortfolio portfolio, Clock clock, ObjectMapper mapper) {
        this(db, history, gateway, portfolio, clock, mapper, null);
    }
    BtcEventExecution(QuantLiveRepository db, QuantTradingService history, OkxTradingGateway gateway,
                      QuantLivePortfolio portfolio, Clock clock, ObjectMapper mapper, QuantRiskGate riskGate) {
        this.db=db; this.history=history; this.gateway=gateway; this.portfolio=portfolio; this.clock=clock; this.mapper=mapper;
        this.riskGate=riskGate;
    }
    static String id(String key) { return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString(); }
    static Instant time(JsonNode event,String field) { return OffsetDateTime.parse(event.path(field).asText()).toInstant(); }
    void disabled() { enabled=false; reports=Map.of(); }
    void observe(BtcEventAutomation.Config cfg, JsonNode report) {
        var next = new java.util.HashMap<String,JsonNode>();
        String symbol=report.path("instId").asText();
        var protection=db.protection(cfg.account());
        boolean protectedAccount=protection!=null && protection.active();
        for (JsonNode event:report.path("events")) {
            String key=event.path("event_id").asText();
            if (time(event,"breakout_close_bjt").isBefore(cfg.since())) continue;
            next.put(key,event);
            if (protectedAccount) continue;
            String sessionId=id(cfg.account()+"/"+key);
            if (db.find(cfg.account(),sessionId).isPresent()) continue;
            var spec=gateway.instrument(symbol);
            var params=mapper.createObjectNode().put("eventId",key).put("direction",event.path("direction").asText())
                    .put("margin",cfg.margin()).put("leverage",cfg.leverage()).put("reward",cfg.reward())
                    .put("expiresAt",time(event,"breakout_close_bjt").plusSeconds(900L*report.path("waitBars15m").asInt()).toString());
            var now=clock.instant();
            db.insert(new Session(sessionId,cfg.account(),TEMPLATE,"BTC 突破回踩",symbol,"15m",params,
                    spec.path("minSz").decimalValue(),spec.path("tickSz").decimalValue(),"RUNNING","STOPPED",
                    now,now,null,null,"等待15分钟回踩收盘确认。",mapper.createObjectNode()));
        }
        enabled=true; reports=next;
    }
    private void state(Session s,ObjectNode rt,String status,String message) {
        if (s.status().equals(status) && rt.equals(s.runtime()) && message.equals(s.message())) return;
        db.update(s.sessionId(),status,s.terminalStatus(),clock.instant(),message,rt,s.lastBarTime(),clock.instant());
    }
    void tick(Session s) {
        ObjectNode rt=s.runtime().deepCopy();
        String client=id(s.sessionId()+"/entry");
        if (db.owns(s,client)) { manage(s,rt,client); return; }
        var protection=db.protection(s.accountId());
        if (protection!=null && protection.active()) {
            String reason="紧急风险保护已启用："+protection.reason();
            db.recordRejected(s,mapper.createObjectNode().put("clientOrderId",client).put("instId",s.instId())
                    .put("direction",s.parameters().path("direction").asText().equals("long")?"LONG":"SHORT")
                    .put("offset","OPEN").put("type","LIMIT"),reason);
            state(s,rt,"STOPPED","已拦截本次事件开仓。"+reason);
            return;
        }
        if (s.status().equals("STOPPING") || Boolean.FALSE.equals(armed())) {
            state(s,rt,"STOPPED","本事件已停止。"); return;
        }
        var ev=reports.get(s.parameters().path("eventId").asText());
        if (ev==null) {
            if (clock.instant().isAfter(time(s.parameters(),"expiresAt"))) state(s,rt,"STOPPED","回踩窗口已结束。");
            return;
        }
        switch(ev.path("status").asText()) {
            case "expired","invalidated" -> state(s,rt,"STOPPED","回踩窗口超时或关键位已失效。");
            case "confirmed" -> enter(s,rt,client,ev);
            case "pending" -> {
                if (clock.instant().isAfter(time(s.parameters(),"expiresAt").plusSeconds(60))) state(s,rt,"STOPPED","回踩窗口已结束。");
                else state(s,rt,"RUNNING","等待15分钟回踩收盘确认。");
            }
            default -> throw new IllegalStateException("未知回踩状态");
        }
    }
    // A process restart must hydrate the configuration before deciding a pending event is disabled.
    private boolean configured;
    void ready() { configured=true; }
    private Boolean armed() { return configured ? enabled : null; }
    static boolean timely(Instant close,Instant now) {
        return !now.isBefore(close) && now.isBefore(close.plusSeconds(60));
    }
    static BigDecimal target(BigDecimal fill, BigDecimal stop, BigDecimal reward, BigDecimal tick, boolean buy) {
        BigDecimal risk=fill.subtract(stop);
        if (risk.signum()!=(buy?1:-1)) throw new IllegalArgumentException("入场已越过止损价");
        return fill.add(risk.multiply(reward)).divide(tick,0,buy?RoundingMode.CEILING:RoundingMode.FLOOR).multiply(tick);
    }
    static BigDecimal stop(java.util.List<Candle> bars, BigDecimal tick, boolean buy) {
        if (bars.isEmpty()) throw new IllegalArgumentException("回踩区间缺少行情");
        return buy ? bars.stream().map(Candle::low).min(BigDecimal::compareTo).orElseThrow().divide(tick,0,RoundingMode.FLOOR).subtract(BigDecimal.ONE).multiply(tick)
                : bars.stream().map(Candle::high).max(BigDecimal::compareTo).orElseThrow().divide(tick,0,RoundingMode.CEILING).add(BigDecimal.ONE).multiply(tick);
    }
    private void enter(Session s,ObjectNode rt,String client,JsonNode ev) {
        Instant confirmed=time(ev,"resolved_bjt");
        if (!timely(confirmed,clock.instant())) {state(s,rt,"STOPPED","已错过确认后的开盘窗口。");return;}
        boolean buy=s.parameters().path("direction").asText().equals("long");
        String symbol=s.instId();
        var bars=history.confirmedWindow(symbol,"15m",time(ev,"retest_seen_bjt").minusSeconds(900).toEpochMilli(),confirmed.toEpochMilli());
        BigDecimal stop=stop(bars,s.priceTick(),buy);
        JsonNode raw=gateway.state();
        if (!raw.path("connection").path("connected").asBoolean() || !raw.path("positions").isArray()) return;
        var book=portfolio.refresh(symbol,raw);
        portfolio.requireManaged(book,false);
        ObjectNode intent=mapper.createObjectNode().put("direction",buy?"LONG":"SHORT").put("offset","OPEN").put("type","LIMIT")
                .put("instId",symbol).put("clientOrderId",client).put("stopPrice",stop).put("protectionId",id(s.sessionId()+"/oco"))
                .put("executionPolicy","FOK_ENTRY");
        if (portfolio.conflictsWithOpening(book,intent)) {state(s,rt,"STOPPED","反向仓位或委托冲突，已跳过。");return;}
        BigDecimal leverage=s.parameters().path("leverage").decimalValue();
        if (gateway.isolatedLeverage(symbol).compareTo(leverage)!=0) {state(s,rt,"STOPPED","账户逐仓杠杆与事件配置不符。");return;}
        var spec=gateway.instrument(symbol);
        var quote=gateway.ticker(symbol);
        BigDecimal limit=quote.path(buy?"askPrice":"bidPrice").decimalValue();
        BigDecimal mark=quote.path("last").decimalValue();
        if (limit.signum()<=0 || (buy?limit.min(mark):limit.max(mark)).compareTo(stop)*(buy?1:-1)<=0) {
            state(s,rt,"STOPPED","当前价格已越过止损。");return;
        }
        BigDecimal notional=s.parameters().path("margin").decimalValue().multiply(leverage);
        ObjectNode sizing=quote.deepCopy();
        sizing.put("last",mark.max(limit));
        BigDecimal quantity=QuantNotionalSizing.contracts(notional,spec,sizing,clock.instant());
        BigDecimal tp=target(limit,stop,s.parameters().path("reward").decimalValue(),s.priceTick(),buy);
        intent.put("entryDeadline",confirmed.plusSeconds(60).toString());
        if (tp.signum()<=0 || !timely(confirmed,clock.instant())) {state(s,rt,"STOPPED","本次入场窗口或目标价无效。");return;}
        intent.put("volume",quantity).put("price",limit).put("targetPrice",tp);
        if (riskGate != null) {
            state(s, rt, "RUNNING", "回踩已确认，正在核对统一风险。");
            try {
                riskGate.requireNewRisk(s.accountId(), raw,
                        new QuantRiskProposal(symbol, buy ? "LONG" : "SHORT", quantity, limit, spec));
            } catch (RuntimeException exception) {
                String reason = exception instanceof ResponseStatusException response && response.getReason() != null
                        ? response.getReason() : "统一风险评估不可用，已拦截新增风险。";
                db.recordRejected(s, intent.deepCopy(), reason);
                state(s, rt, "STOPPED", "已拦截本次事件开仓。" + reason);
                return;
            }
        }
        intent=QuantMakerOrder.rememberArrivalBook(intent,quote,s.priceTick(),clock.instant());
        db.eventUnit(s,quantity);
        db.own(s,client,clock.instant());
        var routed=portfolio.route(s,intent,book);
        db.saveOrder(s,gateway.eventEntry(routed));
        state(s,rt,"RUNNING","已提交本事件唯一入场委托，正在核对成交与保护单。");
    }
    private void manage(Session s,ObjectNode rt,String client) {
        var link=db.links(s).stream().filter(l->l.clientOrderId().equals(client)).findFirst().orElseThrow();
        JsonNode order=link.order();
        if (order==null || !Set.of("ALLTRADED","CANCELLED").contains(order.path("status").asText())) {
            try { order=gateway.order(s.instId(),client); }
            catch(ResponseStatusException e) {
                if(e.getStatusCode().value()==404 && link.lastAttemptAt().plusSeconds(60).isBefore(clock.instant())) {
                    state(s,rt,"STOPPED","交易所确认无此入场委托，事件结束。");return;
                }
                throw e;
            }
            db.saveOrder(s,order);
            if (!Set.of("ALLTRADED","CANCELLED").contains(order.path("status").asText())) return;
        }
        if (order.path("traded").decimalValue().signum()==0) {state(s,rt,"STOPPED","开盘委托未成交，事件结束。");return;}
        String protection=id(s.sessionId()+"/oco");
        for (JsonNode attached:order.path("attachments")) {
            if (!attached.path("failCode").asText("").matches("0?") && protection.replace("-","").equals(attached.path("attachAlgoClOrdId").asText())) {
                state(s,rt,"FLATTENING","交易所拒绝保护委托，正在平掉本事件持仓。");return;
            }
        }
        JsonNode algo;
        try { algo=gateway.eventAlgo(protection); }
        catch (RuntimeException e) {
            // The exchange may add a rejection to the parent after reporting its final fill.
            db.saveOrder(s,gateway.order(s.instId(),client));
            throw e;
        }
        if (!s.instId().equals(algo.path("instId").asText()) || !order.path("volume").isNumber()
                || new BigDecimal(algo.path("sz").asText()).compareTo(order.path("traded").decimalValue()) != 0) throw new IllegalStateException("保护合约不符");
        boolean buy=s.parameters().path("direction").asText().equals("long");
        var children=new LinkedHashSet<String>();
        for(var child:algo.path("ordIdList")) children.add(child.asText());
        if (!algo.path("ordId").asText("").isBlank()) children.add(algo.path("ordId").asText());
        boolean pending=false;
        for(String child:children) {
            var data=gateway.eventChild(s.instId(),child,id(s.sessionId()+"/exit/"+child));
            if(!data.path("direction").asText().equals(buy?"SHORT":"LONG")) throw new IllegalStateException("保护方向不符");
            db.recordEventChild(s,data,clock.instant());
            pending |= !Set.of("ALLTRADED","CANCELLED").contains(data.path("status").asText());
        }
        String phase=algo.path("state").asText();
        if (!algo.path("side").asText().equals(buy?"sell":"buy")) throw new IllegalStateException("保护方向不符");
        if (phase.equals("live") || phase.equals("pause")) {
            if ("FLATTEN".equals(s.terminalStatus()) || phase.equals("pause")) {gateway.cancelEventAlgo(s.instId(),algo.path("algoId").asText());return;}
            BigDecimal fill=order.path("averageFillPrice").decimalValue(), sl=link.intent().path("stopPrice").decimalValue();
            if ((buy?1:-1)*fill.compareTo(sl)<=0) {gateway.cancelEventAlgo(s.instId(),algo.path("algoId").asText());return;}
            BigDecimal tp=target(fill,sl,s.parameters().path("reward").decimalValue(),s.priceTick(),buy);
            if (new BigDecimal(algo.path("tpTriggerPx").asText()).compareTo(tp)!=0) gateway.updateEventTarget(s.instId(),protection,tp);
            rt.put("fillPrice",fill).put("stopPrice",sl).put("targetPrice",tp);
            state(s,rt,"RUNNING","已成交 "+fill+"，止损 "+sl+"，止盈 "+tp+"。");return;
        }
        if(pending || !Set.of("effective","canceled","order_failed","partially_effective").contains(phase)
                || phase.equals("effective") && children.isEmpty() || phase.equals("partially_effective")) return;
        // No further algo can fire. Existing flatten reconciles the net and closes only the owned remainder.
        state(s,rt,"FLATTENING","保护单已终结，正在核对本策略剩余仓位。");
    }
}
