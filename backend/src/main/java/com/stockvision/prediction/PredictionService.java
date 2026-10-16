package com.stockvision.prediction;

import static com.stockvision.prediction.PredictionModels.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.crypto.Candle;
import jakarta.annotation.PostConstruct;
import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Clock;
import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Service
class PredictionService {
    private static final Logger log=LoggerFactory.getLogger(PredictionService.class);
    private static final int MAX_QUEUE = 8;
    private final PredictionRepository repository;
    private final PredictionClient client;
    private final PredictionCandles candles;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final ReentrantLock execution = new ReentrantLock();
    private final Object admission = new Object();
    private long outcomesChecked;

    @Autowired PredictionService(PredictionRepository repository, PredictionClient client, PredictionCandles candles, ObjectMapper mapper) {
        this(repository,client,candles,mapper,Clock.systemUTC());
    }
    PredictionService(PredictionRepository repository, PredictionClient client, PredictionCandles candles, ObjectMapper mapper, Clock clock) {
        this.repository=repository; this.client=client; this.candles=candles; this.mapper=mapper; this.clock=clock;
    }
    @PostConstruct void recover() { repository.failInflight(clock.instant()); }
    State state(String rawOwner) {
        String owner=uuid(rawOwner,"账户标识");
        resolveOutcomes(false);
        return new State(PredictionCandles.INSTRUMENT,PredictionCandles.BAR,defaults(),candles.summary(),repository.strategies(owner),repository.models(owner),repository.predictions(owner),repository.tasks(owner),repository.backtests(owner),new PredictionModels.Service(client.available()));
    }
    Strategy save(String rawOwner,JsonNode input) {
        String owner=uuid(rawOwner,"账户标识"); object(input,Set.of("name","config"));
        if(!input.path("name").isTextual())throw bad("请填写策略版本名称。");
        String name=input.path("name").asText().trim();
        if(name.isEmpty() || name.length()>100 || name.chars().anyMatch(Character::isISOControl))throw bad("策略版本名称为 1 至 100 个字符，不能包含控制字符。");
        JsonNode config=input.path("config"); configShape(config);
        ObjectNode payload=mapper.createObjectNode(); payload.set("config",config);
        JsonNode normalized=client.validate(payload).path("config");
        configShape(normalized);
        if(normalized.size()!=defaults().size())throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"预测服务返回的策略参数不完整。");
        Strategy row=new Strategy(UUID.randomUUID().toString(),name,clock.instant(),normalized.deepCopy());
        repository.insertStrategy(owner,row);return row;
    }
    Task sync(String rawOwner,JsonNode input) {
        String owner=uuid(rawOwner,"账户标识");object(input,Set.of("count"));
        if(!input.path("count").isIntegralNumber() || !input.path("count").canConvertToInt())throw bad("同步数量必须为 600 至 10000 的整数。");
        int count=input.path("count").intValue(); if(count<600 || count>10000)throw bad("同步数量必须为 600 至 10000 的整数。");
        return enqueue(owner,"SYNC",null,input);
    }
    Task train(String rawOwner,JsonNode input) {return strategyJob(rawOwner,input,"TRAIN");}
    Task backtest(String rawOwner,JsonNode input) {return strategyJob(rawOwner,input,"BACKTEST");}
    private Task strategyJob(String rawOwner,JsonNode input,String kind) {
        String owner=uuid(rawOwner,"账户标识"); object(input,Set.of("strategyId"));
        Strategy strategy=requireStrategy(owner,uuid(input.path("strategyId").asText(),"策略版本标识"));
        candles.forJob(); // Reject a known unusable dataset before admitting expensive work.
        return enqueue(owner,kind,strategy.id(),input);
    }
    private Task enqueue(String owner,String kind,String strategyId,JsonNode input) {
        synchronized(admission) {
            if(repository.activeTaskCount()>=MAX_QUEUE)throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"预测任务队列已满，请等待已有任务完成。");
            if(strategyId!=null && repository.strategyTaskExists(owner,strategyId,kind))throw new ResponseStatusException(HttpStatus.CONFLICT,"此策略版本已有相同任务排队或运行，请等待完成。");
            Task task=new Task(UUID.randomUUID().toString(),kind,"QUEUED",strategyId,clock.instant(),clock.instant(),null,null);
            repository.insertTask(owner,task,input);return task;
        }
    }
    Task task(String rawOwner,String rawId) {
        String owner=uuid(rawOwner,"账户标识");Task task=repository.task(owner,uuid(rawId,"任务标识"));
        if(task==null)throw missing("当前账户没有此预测任务。");return task;
    }
    Prediction predict(String rawOwner,JsonNode input) {
        String owner=uuid(rawOwner,"账户标识");object(input,Set.of("strategyId","modelId"));
        Strategy strategy=requireStrategy(owner,uuid(input.path("strategyId").asText(),"策略版本标识"));
        Model model=repository.model(owner,uuid(input.path("modelId").asText(),"模型标识"));
        if(model==null)throw missing("当前账户没有此模型。");
        if(!strategy.id().equals(model.strategyId()))throw new ResponseStatusException(HttpStatus.CONFLICT,"模型仅适用于训练时的策略版本，请选择对应版本或重新训练。");
        if(!execution.tryLock())throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"同步、训练或回测任务正在运行，请完成后生成预测。");
        try {
            List<Candle> values=candles.forPrediction();
            ObjectNode payload=payload(strategy,values);payload.put("modelId",model.id());
            JsonNode result=client.predict(payload); validatePrediction(result,strategy,values.getLast());
            ObjectNode saved=result.deepCopy(); saved.put("signalTime",clock.millis());
            Prediction prediction=new Prediction(UUID.randomUUID().toString(),strategy.id(),model.id(),clock.instant(),saved,mapper.createObjectNode().put("status","PENDING"));
            repository.insertPrediction(owner,prediction);resolveOutcomes(false);return prediction;
        }finally{execution.unlock();}
    }
    void runNext() {
        if(!execution.tryLock())return;
        try {
            Work work=repository.nextQueued();
            if(work==null){resolveOutcomes(true);return;}
            Task task=work.task(); if(!repository.claim(work.owner(),task.id(),clock.instant()))return;
            try {
                JsonNode result;
                if("SYNC".equals(task.kind()))result=candles.sync(work.input().path("count").intValue());
                else {
                    Strategy strategy=requireStrategy(work.owner(),task.strategyId());
                    ObjectNode payload=payload(strategy,candles.forJob());
                    if("TRAIN".equals(task.kind())) {
                        JsonNode raw=client.train(payload);String modelId=uuid(raw.path("modelId").asText(),"模型返回标识");
                        if(!raw.path("metrics").isObject() || !raw.path("training").isObject() || !raw.path("configHash").isTextual())throw new IllegalStateException("Invalid ML model metadata");
                        Model model=new Model(modelId,strategy.id(),clock.instant(),raw);repository.insertModel(work.owner(),model);result=mapper.valueToTree(model);
                    } else if("BACKTEST".equals(task.kind())) {
                        result=client.backtest(payload);
                        if(!result.path("metrics").isObject() || !result.path("equityCurve").isArray() || !result.path("trades").isArray())throw new IllegalStateException("Invalid ML backtest result");
                        repository.insertBacktest(work.owner(),strategy.id(),task.id(),result,clock.instant());
                    } else throw new IllegalStateException("Unknown prediction task");
                }
                repository.finish(work.owner(),task.id(),"SUCCEEDED",result,null,clock.instant());
                resolveOutcomes(false);
            } catch(RuntimeException failure) {
                log.warn("Prediction task failed: kind={}, type={}, status={}",task.kind(),failure.getClass().getSimpleName(),failure instanceof ResponseStatusException e?e.getStatusCode().value():500);
                String message="预测任务未完成，请检查数据与服务状态后重新提交。";
                if(failure instanceof ResponseStatusException e && e.getReason()!=null && e.getReason().matches("[\\p{IsHan}\\p{Punct}\\p{Space}A-Za-z0-9至]*") && e.getReason().length()<=500)message=e.getReason();
                repository.finish(work.owner(),task.id(),"FAILED",null,message,clock.instant());
            }
        }finally{execution.unlock();}
    }
    private ObjectNode payload(Strategy strategy,List<Candle> values){ObjectNode payload=mapper.createObjectNode();payload.set("config",strategy.config());payload.set("candles",candles.json(values));return payload;}
    private Strategy requireStrategy(String owner,String id){Strategy strategy=repository.strategy(owner,id);if(strategy==null)throw missing("当前账户没有此策略版本。");return strategy;}
    private void validatePrediction(JsonNode result,Strategy strategy,Candle candle) {
        long time=PredictionCandles.time(candle),close=time+PredictionCandles.HOUR;
        if(!result.path("candleTime").isIntegralNumber() || result.path("candleTime").asLong()!=time
                || result.path("candleCloseTime").asLong()!=close || result.path("horizonTargetTime").asLong()!=close+strategy.config().path("horizon").asLong()*PredictionCandles.HOUR
                || !result.path("referencePrice").isNumber() || result.path("referencePrice").decimalValue().compareTo(candle.close())!=0
                || !Set.of("UP","DOWN","SIDEWAYS").contains(result.path("mlClass").asText())
                || !Set.of("LONG","SHORT","WAIT").contains(result.path("signal").asText()) || !result.path("reasons").isArray())
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"预测服务返回的时间、价格或方向不符合当前已收盘行情。");
        double sum=0;
        for(String key:List.of("up","down","sideways")){JsonNode n=result.path("probabilities").path(key);if(!n.isNumber() || !Double.isFinite(n.asDouble()) || n.asDouble()<0 || n.asDouble()>1)throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"预测服务返回了无效概率。");sum+=n.asDouble();}
        if(Math.abs(sum-1)>0.001)throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"预测服务概率不满足归一化要求。");
    }
    synchronized void resolveOutcomes(boolean refresh) {
        if(refresh && clock.millis()-outcomesChecked<60_000)return;
        List<PredictionRepository.Pending> pending=repository.pending();
        if(pending.isEmpty())return;
        boolean due=pending.stream().anyMatch(p->p.prediction().result().path("horizonTargetTime").asLong(Long.MAX_VALUE)<=clock.millis());
        if(!due)return;
        try {
            if(refresh){outcomesChecked=clock.millis();candles.refreshRecent();}
            var byTime=new java.util.HashMap<Long,Candle>(); for(Candle candle:candles.dataset().all())byTime.put(PredictionCandles.time(candle),candle);
            for(var item:pending){Prediction p=item.prediction();long target=p.result().path("horizonTargetTime").asLong(Long.MAX_VALUE);
                if(target>clock.millis())continue;Candle actual=byTime.get(target-PredictionCandles.HOUR);if(actual==null)continue;
                Strategy strategy=repository.strategy(item.owner(),p.strategyId());if(strategy==null)continue;
                BigDecimal reference=p.result().path("referencePrice").decimalValue();if(reference.signum()<=0)continue;
                BigDecimal value=actual.close().divide(reference,MathContext.DECIMAL128).subtract(BigDecimal.ONE);
                BigDecimal threshold=strategy.config().path("moveThreshold").decimalValue();
                String actualClass=value.compareTo(threshold)>0?"UP":value.compareTo(threshold.negate())<0?"DOWN":"SIDEWAYS";
                ObjectNode outcome=mapper.createObjectNode().put("status","RESOLVED").put("actualReturn",value).put("actualClass",actualClass).put("correct",actualClass.equals(p.result().path("mlClass").asText()));
                repository.resolve(item.owner(),p.id(),outcome);
            }
        }catch(RuntimeException ignored){ /* A quote outage never invents a resolved forecast or blocks saved history reads. */ }
    }
    ObjectNode defaults() {
        ObjectNode out=mapper.createObjectNode();
        out.put("horizon",4).put("moveThreshold",0.005).put("emaFast",20).put("emaSlow",60).put("rsiPeriod",14)
                .put("rsiLongMin",45).put("rsiLongMax",72).put("rsiShortMin",28).put("rsiShortMax",55)
                .put("minProbability",0.62).put("minProbabilityGap",0.18).put("useTrendFilter",true).put("useRsiFilter",true).put("useVolumeFilter",true)
                .put("minVolumeRatio",1.1).put("maxAtrRatio",0.025).put("riskFraction",0.005).put("stopAtr",1.5).put("rewardRisk",2)
                .put("maxHoldingBars",8).put("initialCapital",10000).put("feeRate",0.0005).put("slippageRate",0.0002).put("allowShort",true);return out;
    }
    private void configShape(JsonNode config) {
        if(config==null || !config.isObject() || config.toString().length()>5000)throw bad("策略参数必须为有效 JSON 对象，不能超过 5000 字符。");
        var defaults=defaults();Iterator<String> keys=config.fieldNames();
        while(keys.hasNext()){String key=keys.next();JsonNode value=config.path(key);JsonNode type=defaults.path(key);
            if(type.isMissingNode())throw bad("策略参数包含未知字段。");
            if(type.isBoolean() ? !value.isBoolean() : !value.isNumber() || !Double.isFinite(value.asDouble()) || value.decimalValue().abs().compareTo(new BigDecimal("1000000000"))>0)throw bad("策略参数类型或范围无效。");
        }
    }
    static void object(JsonNode input,Set<String> keys){if(input==null || !input.isObject() || input.toString().length()>6000)throw bad("请求必须为有效且有界的 JSON 对象。");input.fieldNames().forEachRemaining(key->{if(!keys.contains(key))throw bad("请求包含未知字段。");});}
    static String uuid(String raw,String field){try{String canonical=UUID.fromString(raw).toString();if(!canonical.equalsIgnoreCase(raw))throw new IllegalArgumentException();return canonical;}catch(RuntimeException e){throw bad(field+"必须是 UUID。");}}
    private static ResponseStatusException bad(String detail){return new ResponseStatusException(HttpStatus.BAD_REQUEST,detail);}
    private static ResponseStatusException missing(String detail){return new ResponseStatusException(HttpStatus.NOT_FOUND,detail);}
}
