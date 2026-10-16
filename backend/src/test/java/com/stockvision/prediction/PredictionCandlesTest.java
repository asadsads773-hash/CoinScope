package com.stockvision.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockvision.crypto.Candle;
import com.stockvision.crypto.CryptoCandleHistoryWriter;
import com.stockvision.crypto.OkxPublicClient;
import com.stockvision.storage.CandleHistoryReader;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class PredictionCandlesTest {
    final ObjectMapper mapper=new ObjectMapper();
    final long boundary=Instant.parse("2026-10-11T08:00:00Z").toEpochMilli();
    CandleHistoryReader reader;CryptoCandleHistoryWriter writer;OkxPublicClient client;PredictionCandles service;
    @BeforeEach void setUp(){reader=mock(CandleHistoryReader.class);writer=mock(CryptoCandleHistoryWriter.class);client=mock(OkxPublicClient.class);service=new PredictionCandles(reader,writer,client,mapper,Clock.fixed(Instant.ofEpochMilli(boundary+1_000),ZoneOffset.UTC));}
    Candle candle(long time,boolean confirmed){return new Candle(Instant.ofEpochMilli(time).toString(),new BigDecimal("100"),new BigDecimal("102"),new BigDecimal("99"),new BigDecimal("101"),"12","1200",confirmed);}
    List<Candle> history(int count){var out=new ArrayList<Candle>();for(int i=count;i>=1;i--)out.add(candle(boundary-i*PredictionCandles.HOUR,true));return out;}
    @Test void unfinishedAndFutureRowsCannotLeakIntoFeatures(){var values=new ArrayList<>(history(600));values.add(candle(boundary,true));values.add(candle(boundary+PredictionCandles.HOUR,true));values.add(candle(boundary-PredictionCandles.HOUR,false));var clean=PredictionCandles.usable(values,boundary);assertEquals(600,clean.size());assertEquals(boundary-PredictionCandles.HOUR,PredictionCandles.time(clean.getLast()));}
    @Test void rejectsConflictingDuplicateRatherThanChoosingAnArbitraryPrice(){var one=candle(boundary-PredictionCandles.HOUR,true);var conflict=new Candle(one.datetime(),one.open(),new BigDecimal("105"),one.low(),new BigDecimal("103"),one.volume(),one.quoteVolume(),true);assertThrows(ResponseStatusException.class,()->PredictionCandles.usable(List.of(one,conflict),boundary));}
    @Test void detectsGapAndTrainsOnlyTheLatestContiguousSuffix(){var values=history(800);values.remove(100);when(reader.readDescending(anyString(),anyString(),anyLong(),anyInt())).thenReturn(values);assertEquals(1,service.summary().gaps());assertEquals(699,service.forJob().size());assertEquals(PredictionCandles.time(values.get(100)),PredictionCandles.time(service.forJob().getFirst()));}
    @Test void missingRecentHistoryCannotBeFilledFromTheOlderSideOfAGap(){var values=history(800);values.remove(400);when(reader.readDescending(anyString(),anyString(),anyLong(),anyInt())).thenReturn(values);assertThrows(ResponseStatusException.class,service::forJob);}
    @Test void unknownQuoteTurnoverIsRejectedWithoutInventingZero(){var c=candle(boundary-PredictionCandles.HOUR,true);var incomplete=new Candle(c.datetime(),c.open(),c.high(),c.low(),c.close(),c.volume(),null,true);assertThrows(ResponseStatusException.class,()->PredictionCandles.usable(List.of(incomplete),boundary));}
    @Test void rejectsHourlyMisalignmentAndImpossibleOhlc(){assertThrows(ResponseStatusException.class,()->PredictionCandles.usable(List.of(candle(boundary-1,true)),boundary));var c=candle(boundary-PredictionCandles.HOUR,true);assertThrows(ResponseStatusException.class,()->PredictionCandles.usable(List.of(new Candle(c.datetime(),c.open(),new BigDecimal("99"),c.low(),c.close(),c.volume(),c.quoteVolume(),true)),boundary));}
    @Test void staleClosedBarsCannotProduceCurrentPrediction()throws Exception{when(client.get(eq("/api/v5/market/candles"),anyMap())).thenReturn(mapper.readTree("[[\""+(boundary-2*PredictionCandles.HOUR)+"\",\"100\",\"102\",\"99\",\"101\",\"12\",\"1\",\"1200\",\"1\"]]"));var history=history(601);history.removeLast();when(reader.readDescending(anyString(),anyString(),anyLong(),anyInt())).thenReturn(history);assertThrows(ResponseStatusException.class,service::forPrediction);verify(writer).upsert(eq("BTC-USDT-SWAP"),eq("1H"),anyList());}
    @Test void stateSummaryIsBoundedAndCachesTheSharedStoreRead(){when(reader.readDescending(anyString(),anyString(),anyLong(),anyInt())).thenReturn(history(800));assertEquals(200,service.summary().latestCandles().size());assertEquals(800,service.summary().count());verify(reader,times(1)).readDescending("BTC-USDT-SWAP","1H",boundary,10000);}
    @Test void payloadPreservesActualQuoteVolumeAndAscendingTime(){var payload=service.json(history(600));assertEquals(600,payload.size());assertEquals(new BigDecimal("1200"),payload.get(0).path("quoteVolume").decimalValue());assertTrue(payload.get(0).path("time").asLong()<payload.get(599).path("time").asLong());assertEquals(7,payload.get(0).size());}
    @Test void explicitSyncAdvancesPublicPaginationAndWritesOnlyClosedRows(){var all=history(600);when(client.get(eq("/api/v5/market/history-candles"),anyMap())).thenAnswer(invocation->{String before=((java.util.Map<String,String>)invocation.getArgument(1)).get("after");long cutoff=before==null?boundary:Long.parseLong(before);var page=mapper.createArrayNode();all.stream().filter(c->PredictionCandles.time(c)<cutoff).sorted((a,b)->Long.compare(PredictionCandles.time(b),PredictionCandles.time(a))).limit(100).forEach(c->{var row=page.addArray();row.add(String.valueOf(PredictionCandles.time(c))).add("100").add("102").add("99").add("101").add("12").add("1").add("1200").add("1");});return page;});var result=service.sync(600);assertEquals(600,result.path("count").asInt());verify(client,times(6)).get(eq("/api/v5/market/history-candles"),anyMap());verify(writer,times(6)).upsert(eq("BTC-USDT-SWAP"),eq("1H"),argThat(rows->rows.size()==100 && rows.stream().allMatch(c->Boolean.TRUE.equals(c.confirmed()))));}
    @Test void repeatedHistoryCursorTerminatesRatherThanLooping()throws Exception{var page=mapper.readTree("[[\""+(boundary-PredictionCandles.HOUR)+"\",\"100\",\"102\",\"99\",\"101\",\"12\",\"1\",\"1200\",\"1\"]]");when(client.get(anyString(),anyMap())).thenReturn(page);assertThrows(ResponseStatusException.class,()->service.sync(600));verify(client,times(2)).get(anyString(),anyMap());}
}
