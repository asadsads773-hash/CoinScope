package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.common.TransientReadException;
import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class QuantMakerOrderTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final Instant now = Instant.parse("2026-11-06T05:00:00Z");
    private ObjectNode intent(String side, String price) {
        return mapper.createObjectNode().put("type", "LIMIT").put("direction", side).put("price", new BigDecimal(price));
    }
    private ObjectNode quote() {
        return mapper.createObjectNode().put("datetime", now.toString()).put("bidPrice", new BigDecimal("100.23")).put("askPrice", new BigDecimal("100.27"));
    }
    private ObjectNode prepare(ObjectNode intent) { return QuantMakerOrder.prepare(intent, quote(), new BigDecimal("0.1"), now); }

    @Test void marketableBuyUsesBidRoundedDownWithoutChangingTheSignalLimit() {
        ObjectNode original = intent("LONG", "110");
        ObjectNode routed = prepare(original);
        assertEquals(0, new BigDecimal("100.2").compareTo(routed.path("exchangePrice").decimalValue()));
        assertEquals(original.path("price"), routed.path("price"));
        assertTrue(routed.path("postOnly").asBoolean());
        assertFalse(original.has("exchangePrice"));
        assertEquals("ARRIVAL_BOOK",routed.at("/costReference/source").asText());
        assertEquals(0,new BigDecimal("100.23").compareTo(routed.at("/costReference/bid").decimalValue()));
        assertEquals(0,new BigDecimal("100.27").compareTo(routed.at("/costReference/ask").decimalValue()));
        assertEquals(now.toString(),routed.at("/costReference/quoteAt").asText());
        assertFalse(original.has("costReference"));
    }
    @Test void marketableSellUsesAskRoundedUpAndNeverImprovesTheSignalAgainstTheTrader() {
        assertEquals(0, new BigDecimal("100.3").compareTo(prepare(intent("SHORT", "90")).path("exchangePrice").decimalValue()));
        assertEquals(0, new BigDecimal("90").compareTo(prepare(intent("LONG", "90")).path("exchangePrice").decimalValue()));
        assertEquals(0, new BigDecimal("110").compareTo(prepare(intent("SHORT", "110")).path("exchangePrice").decimalValue()));
    }
    @Test void staleFutureMissingAndCrossedQuotesDeferWithoutProducingAnOrder() {
        for (ObjectNode bad : new ObjectNode[]{quote().put("datetime", now.minusSeconds(31).toString()),
                quote().put("datetime", now.plusSeconds(6).toString()), quote().putNull("bidPrice"),
                quote().put("bidPrice", 101), quote().put("askPrice", 0)}) {
            assertThrows(TransientReadException.class, () -> QuantMakerOrder.prepare(intent("LONG", "110"), bad, new BigDecimal("0.1"), now));
        }
    }
}
