package com.stockvision.prediction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.stockvision.crypto.Candle;
import com.stockvision.crypto.CryptoCandleHistoryWriter;
import com.stockvision.crypto.OkxPublicClient;
import com.stockvision.storage.CandleHistoryReader;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
class PredictionCandles {
    static final String INSTRUMENT = "BTC-USDT-SWAP";
    static final String BAR = "1H";
    static final long HOUR = 3_600_000;
    private final CandleHistoryReader reader;
    private final CryptoCandleHistoryWriter writer;
    private final OkxPublicClient publicClient;
    private final ObjectMapper mapper;
    private final Clock clock;
    private volatile Dataset cached;
    private volatile long cachedUntil;

    @Autowired PredictionCandles(CandleHistoryReader reader, CryptoCandleHistoryWriter writer, OkxPublicClient client, ObjectMapper mapper) {
        this(reader, writer, client, mapper, Clock.systemUTC());
    }
    PredictionCandles(CandleHistoryReader reader, CryptoCandleHistoryWriter writer, OkxPublicClient client, ObjectMapper mapper, Clock clock) {
        this.reader=reader; this.writer=writer; this.publicClient=client; this.mapper=mapper; this.clock=clock;
    }
    long boundary() { return Math.floorDiv(clock.millis(), HOUR) * HOUR; }
    synchronized Dataset dataset() {
        if (cached != null && clock.millis() < cachedUntil && cached.boundary() == boundary()) return cached;
        List<Candle> ordered = usable(reader.readDescending(INSTRUMENT, BAR, boundary(), 10000), boundary());
        int gaps = 0, suffixStart = 0;
        for (int i=1;i<ordered.size();i++) if (time(ordered.get(i))-time(ordered.get(i-1)) != HOUR) { gaps++; suffixStart=i; }
        cached = new Dataset(ordered, ordered.subList(suffixStart, ordered.size()), gaps, boundary());
        cachedUntil = clock.millis()+60_000; return cached;
    }
    synchronized void invalidate() { cached = null; }
    PredictionModels.Data summary() {
        Dataset d = dataset(); var all = d.all();
        return new PredictionModels.Data(all.size(), all.isEmpty()?null:time(all.getFirst()), all.isEmpty()?null:time(all.getLast()), d.gaps(), d.suffix().size(), json(all.subList(Math.max(0,all.size()-200),all.size())));
    }
    List<Candle> forJob() {
        List<Candle> suffix = dataset().suffix();
        if (suffix.size()<600) throw invalid("连续已收盘 K 线不足 600 根，请先同步数据；缺口前的数据不会用于训练。");
        return suffix;
    }
    List<Candle> forPrediction() {
        refreshRecent();
        List<Candle> values = forJob();
        if (time(values.getLast()) != boundary()-HOUR) throw invalid("最新已收盘 1H K 线尚未同步，暂不能生成当前预测。");
        return values;
    }
    void refreshRecent() {
        try {
            List<Candle> values=parse(publicClient.get("/api/v5/market/candles", Map.of("instId",INSTRUMENT,"bar",BAR,"limit","100")), boundary());
            if (values.isEmpty()) throw invalid("最新已收盘 K 线尚未可用，请稍后重试。");
            writer.upsert(INSTRUMENT,BAR,values); invalidate();
        } catch (ResponseStatusException e) { throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"OKX 已收盘行情暂不可用，预测未执行，请稍后重试。",e); }
    }
    JsonNode sync(int count) {
        var collected = new TreeMap<Long,Candle>(); Long before=null;
        for (int page=0;page<102 && collected.size()<count;page++) {
            var query=new java.util.LinkedHashMap<String,String>();
            query.put("instId",INSTRUMENT); query.put("bar",BAR); query.put("limit","100");
            if(before!=null)query.put("after",String.valueOf(before));
            List<Candle> rows=parse(publicClient.get("/api/v5/market/history-candles",query),boundary());
            if(rows.isEmpty())break;
            long next=time(rows.getFirst());
            if(before!=null && next>=before)throw invalid("OKX 历史分页未向前推进，同步已停止。");
            Long cursor=before;
            List<Candle> pageRows=rows.stream().filter(row->cursor==null || time(row)<cursor).toList();
            int remaining=count-collected.size();
            if(pageRows.size()>remaining)pageRows=pageRows.subList(pageRows.size()-remaining,pageRows.size());
            for(Candle row:pageRows)collected.put(time(row),row);
            writer.upsert(INSTRUMENT,BAR,pageRows); before=next;
        }
        invalidate();
        if(collected.size()<count)throw invalid("OKX 历史已收盘 K 线不足请求数量，请稍后重试或减少数量。");
        var selected=new ArrayList<>(collected.values()); selected=new ArrayList<>(selected.subList(selected.size()-count,selected.size()));
        for(int i=1;i<selected.size();i++) if(time(selected.get(i))-time(selected.get(i-1))!=HOUR)throw invalid("同步数据存在 1H 时间缺口，暂不能用于连续训练。");
        return mapper.createObjectNode().put("count",selected.size()).put("instrument",INSTRUMENT).put("bar",BAR)
                .put("firstTime",time(selected.getFirst())).put("lastTime",time(selected.getLast())).put("source","OKX");
    }
    List<Candle> parse(JsonNode values,long boundary) {
        if(values==null || !values.isArray())throw invalid("OKX K 线响应无效。");
        var rows=new ArrayList<Candle>();
        for(JsonNode row:values){
            if(!row.isArray() || row.size()<9 || !java.util.Set.of("0","1").contains(row.path(8).asText()))throw invalid("OKX K 线字段无效。");
            if(!"1".equals(row.path(8).asText()))continue;
            try {
                long ts=Long.parseLong(row.path(0).asText()); if(ts>=boundary)continue;
                rows.add(new Candle(Instant.ofEpochMilli(ts).toString(),decimal(row.path(1)),decimal(row.path(2)),decimal(row.path(3)),decimal(row.path(4)),decimal(row.path(5)).toPlainString(),decimal(row.path(7)).toPlainString(),true));
            }catch(RuntimeException e){throw invalid("OKX K 线数值无效。");}
        }
        return usable(rows,boundary);
    }
    static List<Candle> usable(List<Candle> values,long boundary) {
        var sorted=new TreeMap<Long,Candle>();
        for(Candle c:values){
            if(!Boolean.TRUE.equals(c.confirmed()))continue;
            long ts=time(c); if(ts>=boundary)continue;
            if(ts<0 || ts%HOUR!=0 || c.open()==null || c.high()==null || c.low()==null || c.close()==null
                    || c.low().signum()<=0 || c.high().compareTo(c.open().max(c.close()))<0 || c.low().compareTo(c.open().min(c.close()))>0)
                throw invalid("K 线时间或 OHLC 价格无效，不能用于预测。");
            quantity(c.volume()); quantity(c.quoteVolume());
            Candle previous=sorted.putIfAbsent(ts,c);
            if(previous!=null && (!same(previous.open(),c.open()) || !same(previous.high(),c.high()) || !same(previous.low(),c.low()) || !same(previous.close(),c.close()) || quantity(previous.volume()).compareTo(quantity(c.volume()))!=0 || quantity(previous.quoteVolume()).compareTo(quantity(c.quoteVolume()))!=0))
                throw invalid("K 线时间重复且数值冲突，不能用于预测。");
        }
        return List.copyOf(sorted.values());
    }
    ArrayNode json(List<Candle> values){var out=mapper.createArrayNode(); for(Candle c:values)out.addObject().put("time",time(c)).put("open",c.open()).put("high",c.high()).put("low",c.low()).put("close",c.close()).put("volume",quantity(c.volume())).put("quoteVolume",quantity(c.quoteVolume()));return out;}
    static long time(Candle c){try{return Instant.parse(c.datetime()).toEpochMilli();}catch(RuntimeException e){throw invalid("K 线时间无效。");}}
    private static boolean same(BigDecimal a,BigDecimal b){return a.compareTo(b)==0;}
    private static BigDecimal decimal(JsonNode value){return quantity(value.asText());}
    private static BigDecimal quantity(String value){try{var n=new BigDecimal(value);if(n.signum()<0 || n.precision()>38 || n.scale()>18)throw invalid("K 线数量无效。");return n;}catch(RuntimeException e){throw invalid("K 线成交量或成交额未知，不能用于预测。");}}
    static ResponseStatusException invalid(String detail){return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,detail);}
    record Dataset(List<Candle> all,List<Candle> suffix,int gaps,long boundary){ }
}
