package com.stockvision.crypto;

import static com.stockvision.crypto.DecisionEngine.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.quant.DecisionReview;
import jakarta.annotation.PostConstruct;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class DecisionBoard {
    private static final Logger LOG=LoggerFactory.getLogger(DecisionBoard.class);
    private static final List<String> MARKETS=WorkbenchOpportunityService.INSTRUMENTS;
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final OkxPublicClient okx;
    private final CryptoInstrumentAvailabilityService availability;
    private final DecisionReview review;
    private final DecisionResearch research;
    private final Map<String,Long> complete=new HashMap<>();
    private final Map<String,Long> fundingChecked=new HashMap<>();
    private final Map<String,Long> refreshed=new HashMap<>();

    public DecisionBoard(JdbcTemplate db, ObjectMapper mapper, OkxPublicClient okx,
                         CryptoInstrumentAvailabilityService availability, DecisionReview review, DecisionResearch research) {
        this.db=db; this.mapper=mapper; this.okx=okx; this.availability=availability; this.review=review; this.research=research;
    }
    @Bean("decisionScheduler")
    static ThreadPoolTaskScheduler decisionScheduler() {
        var scheduler=new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("decision-");
        return scheduler;
    }
    @PostConstruct
    void init() {
        db.execute("""
            CREATE TABLE IF NOT EXISTS indicator_bar (
             inst VARCHAR(32), t BIGINT, o DOUBLE, h DOUBLE, l DOUBLE, c DOUBLE, v DOUBLE,
             PRIMARY KEY(inst,t))
            """);
        db.execute("""
            CREATE TABLE IF NOT EXISTS indicator_funding (
             inst VARCHAR(32), t BIGINT, rate DOUBLE, PRIMARY KEY(inst,t))
            """);
        db.execute("""
            CREATE TABLE IF NOT EXISTS indicator_event (
             inst VARCHAR(32), cutoff BIGINT, version VARCHAR(40), signal_data TEXT NOT NULL,
             outcome VARCHAR(180), PRIMARY KEY(inst,version,cutoff))
            """);
        db.execute("""
            CREATE TABLE IF NOT EXISTS indicator_snapshot (
             inst VARCHAR(32), cutoff BIGINT, version VARCHAR(40), observed BIGINT,
             payload LONGTEXT NOT NULL, PRIMARY KEY(inst,version,cutoff))
            """);
    }

    @Scheduled(initialDelay=5000,fixedDelay=5000,scheduler="decisionScheduler")
    void scan() {
        long now=System.currentTimeMillis(), at=(now-15000)/STEP*STEP;
        if(MARKETS.stream().allMatch(id->complete.getOrDefault(id,0L)==at)) return;
        Map<String,String> states;
        try { states=availability.getAvailability(String.join(",",MARKETS)); }
        catch(RuntimeException e) { states=Map.of(); }
        for(String id:MARKETS) {
            if(complete.getOrDefault(id,0L)==at) continue;
            try {
                boolean ready=sync(id,at);
                if(now-refreshed.getOrDefault(id,0L)<(ready?15000:45000)) continue;
                var item=calculate(id,at,"available".equals(states.get(id)),ready);
                save(id,at,item);
                refreshed.put(id,now);
                if(ready && item.has("setup") && item.path("fundingFresh").asBoolean() && "available".equals(states.get(id))
                        && !Set.of("RUNNING","QUEUED","RETRYING").contains(item.path("evidence").path("marketJob").asText()))
                    complete.put(id,at);
            } catch(Exception e) {
                LOG.warn("Decision scan {} failed ({}), retrying",id,e.getClass().getSimpleName());
                if(now-refreshed.getOrDefault(id,0L)>45000) {
                    refreshed.put(id,now);
                    save(id,at,base(id,at).put("waiting","行情或研究服务暂不可用，正在重试"));
                }
            }
        }
    }

    private void save(String id,long at,ObjectNode item) {
        db.update("""
            INSERT INTO indicator_snapshot(inst,cutoff,version,observed,payload) VALUES(?,?,?,?,?)
            ON DUPLICATE KEY UPDATE observed=VALUES(observed),payload=VALUES(payload)
            """,id,at,VERSION,System.currentTimeMillis(),item.toString());
    }

    private long edge(String table,String fn,String id) {
        return db.queryForObject("SELECT COALESCE("+fn+"(t),0) FROM "+table+" WHERE inst=?",Long.class,id);
    }

    private long candles(String id,long before) {
        JsonNode data=okx.get("/api/v5/market/history-candles",
                Map.of("instId",id,"bar","15m","after",Long.toString(before),"limit","300"));
        List<Object[]> values=new ArrayList<>();
        long earliest=before;
        for(JsonNode r:data) {
            if(!"1".equals(r.path(8).asText())) continue;
            Bar b=new Bar(Long.parseLong(r.get(0).asText()),number(r,1),number(r,2),number(r,3),number(r,4),number(r,5));
            if(b.t()>=before) continue;
            earliest=Math.min(earliest,b.t());
            values.add(new Object[]{id,b.t(),b.o(),b.h(),b.l(),b.c(),b.v()});
        }
        if(!values.isEmpty()) db.batchUpdate("INSERT IGNORE INTO indicator_bar(inst,t,o,h,l,c,v) VALUES(?,?,?,?,?,?,?)",values);
        return earliest;
    }
    private static double number(JsonNode row,int i) { return Double.parseDouble(row.get(i).asText()); }

    private long funding(String id,long before) {
        JsonNode data=okx.get("/api/v5/public/funding-rate-history",
                Map.of("instId",id,"after",Long.toString(before),"limit","100"));
        long earliest=before;
        List<Object[]> values=new ArrayList<>();
        for(JsonNode r:data) {
            long t=Long.parseLong(r.path("fundingTime").asText());
            double rate=Double.parseDouble(r.path("realizedRate").asText());
            if(t>=before || !id.equals(r.path("instId").asText()) || !Double.isFinite(rate)) continue;
            values.add(new Object[]{id,t,rate});
            earliest=Math.min(earliest,t);
        }
        if(!values.isEmpty()) db.batchUpdate("INSERT IGNORE INTO indicator_funding(inst,t,rate) VALUES(?,?,?)",values);
        return earliest;
    }

    private boolean sync(String id,long at) {
        long last=edge("indicator_bar","MAX",id);
        if(last<at-STEP) candles(id,at);
        long first=edge("indicator_bar","MIN",id);
        if(first==0) return false;
        long goal=monday(at)-91*DAY;
        // Repair a gap left by a long shutdown separately from the older history cursor.
        Long gap=db.queryForObject("""
            SELECT MAX(a.t) FROM indicator_bar a LEFT JOIN indicator_bar b ON
            a.inst=b.inst AND b.t=a.t-900000 WHERE a.inst=? AND a.t>?
            AND b.t IS NULL
            """,Long.class,id,Math.max(first,goal));
        if(gap!=null) candles(id,gap);
        for(int p=0;p<3 && first>goal;p++) {
            long next=candles(id,first);
            if(next>=first) break;
            first=next;
        }
        try {
            if(fundingChecked.getOrDefault(id,0L)!=at) {
                funding(id,at+1);
                long old=edge("indicator_funding","MIN",id);
                for(int p=0;p<2 && old>monday(at)-77*DAY;p++) {
                    long next=funding(id,old);
                    if(next>=old) break;
                    old=next;
                }
                if(old>0 && old<=monday(at)-77*DAY) fundingChecked.put(id,at);
            }
        } catch(RuntimeException e) {
            LOG.warn("Funding data unavailable for {}",id);
        }
        return first<=goal && gap==null && fundingChecked.getOrDefault(id,0L)==at;
    }
    private ObjectNode base(String id,long at) {
        return mapper.createObjectNode().put("instId",id).put("cutoff",at).put("expires",at+STEP)
                .put("version",VERSION).put("state","WAIT").put("decisionStatus","WAITING").put("execution",false);
    }

    private ObjectNode calculate(String id,long at,boolean available,boolean ready) {
        long begin=monday(at)-54*WEEK;
        List<Bar> bars=db.query("SELECT * FROM indicator_bar WHERE inst=? AND t>=? AND t<? ORDER BY t",
                (r,n)->new Bar(r.getLong("t"),r.getDouble("o"),r.getDouble("h"),r.getDouble("l"),
                        r.getDouble("c"),r.getDouble("v")),id,begin,at);
        var item=base(id,at).put("bars",bars.size()).put("available",available).put("ready",ready);
        item.set("chart",mapper.valueToTree(bars.subList(Math.max(0,bars.size()-128),bars.size())));
        if(bars.isEmpty() || bars.getLast().t()!=at-STEP)
            return item.put("waiting","缺少最新已收盘的 15 分钟 K 线");
        NavigableMap<Long,Double> rates=new TreeMap<>();
        db.query("SELECT t,rate FROM indicator_funding WHERE inst=? AND t BETWEEN ? AND ?",
                r->{rates.put(r.getLong(1),r.getDouble(2));},id,begin,at);
        var engine=new DecisionEngine(bars,rates);
        Setup s=engine.signal(bars.size()-1);
        if(s==null) return item.put("waiting","正在补齐连续的周线、日线和 4 小时行情");
        String triggerReason=s.reasons().getLast();
        var triggers=engine.triggers();
        Study buy=engine.study(triggers,1,at), sell=engine.study(triggers,-1,at);
        item.set("longStudy",mapper.valueToTree(buy));
        item.set("shortStudy",mapper.valueToTree(sell));
        item.put("fundingCount",rates.size());
        resolve(id,at,bars,engine);
        var evidence=ready && available ? research.evidence(id,at,bars):mapper.createObjectNode();
        if(rates.isEmpty()) evidence.putNull("latestFundingRate");
        else evidence.put("latestFundingRate",rates.lastEntry().getValue());
        item.set("evidence",evidence);
        if(evidence.has("regime")) s.reasons().add("4 小时研究任务判定为"+("range".equals(evidence.path("regime").asText())?"震荡":"趋势")+"行情");
        boolean turbulent=evidence.path("factors").path("volatility").asDouble()>=.98;
        ArrayNode pipeline=corePipeline(evidence,buy,sell);
        boolean pipelineReady=allCoreStagesReady(pipeline);
        ObjectNode longGate=profitabilityGate(buy,evidence,1,pipelineReady);
        ObjectNode shortGate=profitabilityGate(sell,evidence,-1,pipelineReady);
        item.set("profitabilityGate",mapper.createObjectNode()
                .set("long",longGate));
        ((ObjectNode)item.path("profitabilityGate")).set("short",shortGate);
        item.set("corePipeline",pipeline);
        if(turbulent) s.reasons().add("短期波动处于历史高位，暂停新增风险");
        item.set("setup",mapper.valueToTree(s));
        Study study=s.side()>0?buy:sell;
        boolean fresh=!rates.isEmpty() && at-rates.lastKey()<8*3600000L;
        item.put("fundingFresh",fresh);
        if(!fresh) fundingChecked.remove(id);
        if(!available) item.put("waiting","合约可用性未通过核验");
        else if(!ready || !fresh) item.put("waiting","正在核对连续行情及已结算资金费率");
        else if(turbulent) item.put("waiting","短期波动处于历史高位，暂停新增风险");
        else if(s.side()==0) item.put("waiting",triggerReason);
        else if(!s.accepts(study.rule().filter())) item.put("waiting","趋势或成交量未通过本周候选规则");
        else {
            item.put("state","OBSERVE");
            if(study.probability()!=null) item.put("probability",study.probability());
            boolean gatePassed=(s.side()>0?longGate:shortGate).path("passed").asBoolean(false);
            item.put("decisionStatus",gatePassed?(s.side()>0?"LONG":"SHORT"):"WAITING");
            if(gatePassed) item.put("state","REVIEW").put("waiting","动态盈利门禁通过，仅供复核，尚未批准模拟盘执行");
            else item.put("waiting",study.probability()==null?"独立样本或稳定性不足":"动态盈利门禁未通过");
        }
        if(ready && available && fresh) {
            var facts=mapper.createObjectNode().put("market",id).put("closeTime",at);
            facts.set("setup",item.get("setup"));
            facts.set("research",evidence);
            if(s.side()!=0) facts.set("validation",mapper.valueToTree(study.holdout()));
            String key=VERSION+"-"+id+"-"+at;
            if(s.side()!=0 || at%(16*STEP)==0) review.review(key,facts,item);
            if(!"WAIT".equals(item.path("state").asText())) {
                ObjectNode event=item.deepCopy();
                event.remove(List.of("chart","longStudy","shortStudy"));
                event.set("rule",mapper.valueToTree(study.rule()));
                db.update("INSERT IGNORE INTO indicator_event(inst,cutoff,version,signal_data) VALUES(?,?,?,?)",
                        id,at,VERSION,event.toString());
            }
        }
        return item;
    }

    private ObjectNode profitabilityGate(Study study, JsonNode evidence, int side, boolean pipelineReady) {
        ObjectNode gate=mapper.createObjectNode();
        Stats train=study.train(), validation=study.validation(), holdout=study.holdout();
        double volatility=evidence.path("factors").path("volatility").asDouble(-1);
        double volatilityPenalty=volatility>=0.0 ? Math.max(0, volatility-.80)*.25 : 0;
        double fundingRate=evidence.path("latestFundingRate").asDouble(0d);
        double fundingPenalty=Math.min(.10,Math.abs(fundingRate)*50d);
        double riskBuffer=.02;
        double threshold=Math.min(.80,Math.max(.50,study.threshold()+volatilityPenalty+fundingPenalty+riskBuffer));
        boolean samples=train.n()>=15 && validation.n()>=10 && holdout.n()>=30;
        boolean stable=Math.abs(validation.rate()-holdout.rate())<=.15;
        boolean passed=pipelineReady && study.qualified() && samples && stable && study.probability()!=null
                && study.probability()>=threshold && holdout.lower()>.35
                && train.stress()>0 && validation.stress()>0 && holdout.stress()>0
                && train.drawdown()<20 && validation.drawdown()<20 && holdout.drawdown()<20;
        gate.put("side",side>0?"LONG":"SHORT");
        gate.put("formulaVersion","profitability-gate-v1");
        gate.put("passed",passed);
        gate.put("threshold",threshold);
        gate.put("baseThreshold",study.threshold());
        gate.put("volatilityPenalty",volatilityPenalty);
        gate.put("fundingPenalty",fundingPenalty).put("riskBuffer",riskBuffer);
        if(study.probability()==null) gate.putNull("probability"); else gate.put("probability",study.probability());
        gate.put("holdoutLower",holdout.lower());
        gate.put("trainSamples",train.n()).put("validationSamples",validation.n()).put("holdoutSamples",holdout.n());
        gate.put("trainStress",train.stress()).put("validationStress",validation.stress()).put("holdoutStress",holdout.stress());
        gate.put("trainDrawdown",train.drawdown()).put("validationDrawdown",validation.drawdown()).put("holdoutDrawdown",holdout.drawdown());
        gate.put("stabilityGap",Math.abs(validation.rate()-holdout.rate()));
        gate.put("corePipelineReady",pipelineReady);
        ArrayNode failures=gate.putArray("failures");
        if(!pipelineReady) failures.add("核心研究链仍有模块未完成");
        if(!samples) failures.add("最低样本不足（15/10/30）");
        if(!stable) failures.add("验证与留出胜率差超过 15 个百分点");
        if(study.probability()==null || study.probability()<threshold) failures.add("盈利概率未达到动态门槛");
        if(holdout.lower()<=.35) failures.add("留出盈利概率下界不高于 0.35");
        if(train.stress()<=0 || validation.stress()<=0 || holdout.stress()<=0) failures.add("双倍成本压力下净收益非正");
        if(train.drawdown()>=20 || validation.drawdown()>=20 || holdout.drawdown()>=20) failures.add("回撤超过研究风险上限");
        if(failures.isEmpty()) failures.add("无");
        return gate;
    }

    private boolean allCoreStagesReady(ArrayNode stages) {
        for(JsonNode stage:stages) if(!"READY".equals(stage.path("status").asText())) return false;
        return true;
    }

    private ArrayNode corePipeline(JsonNode evidence, Study longStudy, Study shortStudy) {
        ArrayNode stages=mapper.createArrayNode();
        stage(stages,"market-state","市场状态",evidence.has("regime"),evidence.has("regime")?"已取得 4 小时状态":"等待 4 小时状态任务");
        stage(stages,"price-behavior","价格行为",true,"15 分钟收盘触发与 4 小时区域已计算");
        stage(stages,"backtest","历史回测",longStudy.train().n()>=15 || shortStudy.train().n()>=15,"已登记双侧样本");
        stage(stages,"factor-mining","因子挖掘",evidence.path("factors").size()==3,evidence.path("factors").size()==3?"动量、偏离、波动均已返回":"等待三项因子");
        stage(stages,"fusion","多因子融合",evidence.path("factors").size()==3,"由动态门禁读取双侧证据");
        stage(stages,"out-of-sample","样本外验证",longStudy.holdout().n()>=30 || shortStudy.holdout().n()>=30,"留出段已计算");
        return stages;
    }

    private void stage(ArrayNode stages,String id,String label,boolean ready,String detail) {
        ObjectNode stage=stages.addObject().put("id",id).put("label",label)
                .put("status",ready?"READY":"WAITING").put("detail",detail);
    }

    private void resolve(String id,long at,List<Bar> bars,DecisionEngine engine) {
        List<ObjectNode> open=db.query("""
            SELECT signal_data FROM indicator_event WHERE inst=? AND version=?
             AND outcome IS NULL AND cutoff<? ORDER BY cutoff LIMIT 100
            """,(r,n)->read(r.getString(1)),id,VERSION,at);
        for(ObjectNode event:open) {
            Setup s=mapper.convertValue(event.path("setup"),Setup.class);
            Rule rule=mapper.convertValue(event.path("rule"),Rule.class);
            int i=Collections.binarySearch(bars,new Bar(s.at()-STEP,1,1,1,1,0),Comparator.comparingLong(Bar::t));
            Fill f=i<0?null:engine.replay(i,s,rule);
            if(f==null && at<s.at()+rule.hours()*4*STEP) continue;
            String text=f==null?"未成交或缺少完整回放数据":String.format(Locale.ROOT,
                    "历史回放 · %s · 估算净损益 %+.3f USDT",f.reason(),f.net());
            db.update("UPDATE indicator_event SET outcome=? WHERE inst=? AND version=? AND cutoff=? AND outcome IS NULL",
                    text,id,VERSION,s.at());
        }
    }

    @GetMapping("/api/crypto/decisions")
    public ObjectNode board() {
        long now=System.currentTimeMillis();
        var board=mapper.createObjectNode().put("now",now).put("execution",false);
        List<ObjectNode> items=new ArrayList<>();
        for(String id:MARKETS) {
            var stored=db.query("SELECT payload FROM indicator_snapshot WHERE inst=? AND version=? ORDER BY cutoff DESC LIMIT 1",
                    (rs,n)->read(rs.getString(1)),id,VERSION);
            var item=stored.isEmpty()?base(id,0).put("waiting","等待首次扫描"):stored.getFirst();
            if(item.path("expires").asLong()<=now || item.path("cutoff").asLong()>now) {
                item.put("state","WAIT").put("waiting","等待新一期收盘数据");
                item.remove(List.of("probability","review"));
            }
            var history=item.putArray("history");
            db.query("""
                SELECT signal_data,outcome FROM indicator_event WHERE inst=? AND version=? AND cutoff<?
                ORDER BY cutoff DESC LIMIT 12
                """,rs->{
                    var previous=read(rs.getString(1));
                    if(rs.getString(2)!=null) previous.put("outcome",rs.getString(2));
                    history.add(previous);
                },id,VERSION,item.path("cutoff").asLong());
            items.add(item);
        }
        items.sort(Comparator.comparingDouble(DecisionBoard::rank).reversed());
        Set<Integer> indices=new HashSet<>();
        for(var item:items) {
            String id=item.path("instId").asText();
            if((id.startsWith("QQQ-") || id.startsWith("SPY-")) && !"WAIT".equals(item.path("state").asText())
                    && !indices.add(item.path("setup").path("side").asInt())) {
                item.put("state","WAIT").put("waiting","指数同向风险重复，仅保留排名更高的候选");
                item.remove("probability");
            }
        }
        board.set("items",mapper.valueToTree(items));
        return board;
    }
    static double rank(ObjectNode item) {
        int side=item.path("setup").path("side").asInt();
        JsonNode stats=item.path(side==1?"longStudy":"shortStudy").path("holdout");
        return switch(item.path("state").asText()) {
            case "REVIEW" -> 2+stats.path("lower").asDouble()/(1+stats.path("drawdown").asDouble());
            case "OBSERVE" -> 1+item.path("probability").asDouble();
            default -> 0;
        };
    }
    private ObjectNode read(String raw) {
        try { return (ObjectNode)mapper.readTree(raw); }
        catch(Exception e) { throw new IllegalStateException("Invalid indicator data",e); }
    }
}
