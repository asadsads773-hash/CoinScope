package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

/** Actual signed bill PnL and fees. Never deduct these again from exchange equity. */
@Service
public class QuantIncomeService {
    private static final int MAX_BILL_PAGES = 50;
    private static final long BILL_SCAN_BUDGET_NANOS = Duration.ofSeconds(22).toNanos();
    private final OkxTradingGateway gateway;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final QuantLiveRepository repository;
    private final OkxTradingEnvironment environment;
    private ObjectNode cached;
    private List<QuantStrategyIncome.Bill> cachedBills = List.of();
    @org.springframework.beans.factory.annotation.Autowired
    QuantIncomeService(OKXDemoGateway gateway,ObjectMapper mapper,@Qualifier("quantLiveRepository") QuantLiveRepository repository) {
        this(gateway,mapper,Clock.systemUTC(),repository,OkxTradingEnvironment.DEMO);
    }
    QuantIncomeService(OKXDemoGateway gateway,ObjectMapper mapper,Clock clock) { this(gateway,mapper,clock,null,OkxTradingEnvironment.DEMO); }
    QuantIncomeService(OkxTradingGateway gateway,ObjectMapper mapper,Clock clock,QuantLiveRepository repository,
                       OkxTradingEnvironment environment) {
        this.gateway=gateway;this.mapper=mapper;this.clock=clock;this.repository=repository;this.environment=environment;
    }

    public synchronized JsonNode income() {
        long end=clock.millis();
        if(cached!=null && end>=cached.path("asOfMillis").asLong() && end-cached.path("asOfMillis").asLong()<60_000) return cached.deepCopy();
        long begin=end-Duration.ofDays(7).toMillis();
        BigDecimal gross=BigDecimal.ZERO,fees=BigDecimal.ZERO,funding=BigDecimal.ZERO;
        Set<String> ids=new HashSet<>();String cursor=null;boolean complete=false;int count=0;
        List<QuantStrategyIncome.Bill> bills = new ArrayList<>();
        long scanStarted = System.nanoTime();
        for(int page=0;page<MAX_BILL_PAGES && System.nanoTime()-scanStarted<BILL_SCAN_BUDGET_NANOS;page++) {
            JsonNode rows=gateway.incomeBills(begin,end,cursor);
            if(rows==null || !rows.isArray() || rows.size()>100) throw invalid();
            int added=0;
            for(JsonNode row:rows) {
                String id=row.path("billId").asText();
                if(!id.matches("[0-9]{1,40}")) throw invalid();
                if(!ids.add(id)) continue;
                added++;
                long ts;
                try {ts=Long.parseLong(row.path("ts").asText());} catch(RuntimeException e){throw invalid();}
                if(ts<begin || ts>end) continue;
                if(!"USDT".equals(row.path("ccy").asText()) || !"SWAP".equals(row.path("instType").asText())) throw invalid();
                boolean isFunding="8".equals(row.path("type").asText()) || Set.of("173","174").contains(row.path("subType").asText());
                BigDecimal pnl=number(row,"pnl",isFunding || "2".equals(row.path("type").asText()));
                BigDecimal fee=number(row,"fee","2".equals(row.path("type").asText()));
                bills.add(new QuantStrategyIncome.Bill(row.path("instId").asText(),row.path("ordId").asText(),
                        row.path("mgnMode").asText(), "2".equals(row.path("type").asText()),isFunding,pnl,fee));
                if(isFunding) funding=funding.add(pnl);else gross=gross.add(pnl);
                fees=fees.add(fee);count++;
            }
            if(rows.size()<100){complete=true;break;}
            String next=rows.get(rows.size()-1).path("billId").asText();
            if(added==0 || next.equals(cursor)) throw invalid();
            cursor=next;
        }
        ObjectNode result=mapper.createObjectNode().put("currency","USDT").put("scope","ACCOUNT_LINEAR_SWAP_7D")
                .put("environment",environment.name())
                .put("from",java.time.Instant.ofEpochMilli(begin).toString()).put("asOf",java.time.Instant.ofEpochMilli(end).toString())
                .put("asOfMillis",end).put("complete",complete).put("billCount",count)
                .put("grossRealizedPnl",gross).put("tradingFees",fees).put("fundingPnl",funding);
        if(complete) result.put("netRealizedPnl",gross.add(fees).add(funding));else result.putNull("netRealizedPnl");
        result.put("message",complete?"账户近7天USDT永续已实现收益，含实际手续费与资金费，不含浮动盈亏及出入金；账户权益已包含这些收支。":"近7天账单未读完，已读取 "+count+" 笔，净收益待核对。");
        cachedBills=List.copyOf(bills);cached=result;return result.deepCopy();
    }

    public synchronized JsonNode strategyIncome() {
        ObjectNode account = (ObjectNode) income();
        JsonNode snapshot;
        try { snapshot = gateway.state(); }
        catch (RuntimeException exception) { snapshot = mapper.createObjectNode(); }
        ObjectNode report = QuantStrategyIncome.report(mapper, account, cachedBills, repository.incomeSessions(), repository::links,
                snapshot, Instant.parse(account.path("from").asText()));
        return report.put("environment", environment.name()).put("scope", environment.name() + "_STRATEGIES_7D");
    }
    private static BigDecimal number(JsonNode row,String field,boolean required) {
        String value=row.path(field).asText("");
        if(value.isBlank() && !required)return BigDecimal.ZERO;
        try{return new BigDecimal(value);}catch(RuntimeException e){throw invalid();}
    }
    private static ResponseStatusException invalid(){return new ResponseStatusException(HttpStatus.BAD_GATEWAY,"实际收益账单不完整或无效，暂不显示净收益。");}
}
