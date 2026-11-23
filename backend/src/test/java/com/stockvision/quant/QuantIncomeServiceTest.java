package com.stockvision.quant;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class QuantIncomeServiceTest {
    final ObjectMapper mapper=new ObjectMapper();
    final OKXDemoGateway gateway=mock(OKXDemoGateway.class);
    final Instant now=Instant.parse("2026-11-04T06:00:00Z");
    final QuantIncomeService service=new QuantIncomeService(gateway,mapper,Clock.fixed(now,ZoneOffset.UTC));
    ObjectNode bill(String id,String type,String subtype,String pnl,String fee) {
        return mapper.createObjectNode().put("billId",id).put("type",type).put("subType",subtype).put("pnl",pnl).put("fee",fee)
            .put("ts",now.minusSeconds(60).toEpochMilli()).put("instType","SWAP").put("ccy","USDT");
    }
    @Test void actualNetIncludesPaidAndReceivedFundingFeesAndRebatesExactlyOnce() {
        var rows=mapper.createArrayNode().add(bill("1","2","3","100","-2"))
            .add(bill("2","8","173","-3","0")).add(bill("3","8","174","1","0"))
            .add(bill("4","2","6","-10","0.5"));
        rows.add(rows.get(0));when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(rows);
        var result=service.income();assertTrue(result.path("complete").asBoolean());
        assertEquals(86.5,result.path("netRealizedPnl").asDouble());assertEquals(-2,result.path("fundingPnl").asDouble());
        assertEquals(-1.5,result.path("tradingFees").asDouble());assertEquals(4,result.path("billCount").asInt());
        service.income();verify(gateway,times(1)).incomeBills(anyLong(),anyLong(),isNull());
    }
    @Test void malformedRequiredMoneyNeverBecomesZeroProfit() {
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(mapper.createArrayNode().add(bill("1","2","3","bad","-2")));
        assertThrows(ResponseStatusException.class,service::income);
    }
    @Test void paginationUsesLastBillIdAndStopsOnlyOnShortPage() {
        var first=mapper.createArrayNode();for(int i=1;i<=100;i++)first.add(bill(""+i,"2","3","1","-0.1"));
        when(gateway.incomeBills(anyLong(),anyLong(),isNull())).thenReturn(first);
        when(gateway.incomeBills(anyLong(),anyLong(),eq("100"))).thenReturn(mapper.createArrayNode().add(bill("101","8","173","-5","0")));
        assertEquals(85,service.income().path("netRealizedPnl").asDouble());
    }
    @Test void cappedHistoryMustNotMasqueradeAsCompleteIncome() {
        when(gateway.incomeBills(anyLong(),anyLong(),any())).thenAnswer(call->{int offset=call.getArgument(2)==null?0:Integer.parseInt(call.getArgument(2));var rows=mapper.createArrayNode();for(int i=1;i<=100;i++)rows.add(bill(""+(offset+i),"2","3","1","0"));return rows;});
        var result=service.income();assertFalse(result.path("complete").asBoolean());assertTrue(result.path("netRealizedPnl").isNull());
    }
}
