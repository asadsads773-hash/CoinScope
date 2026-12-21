package com.stockvision.quant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class QuantNotionalSizingTest {
    final ObjectMapper mapper = new ObjectMapper();
    final Instant now = Instant.parse("2026-11-16T12:00:00Z");
    ObjectNode instrument() { return mapper.createObjectNode().put("instId", "BTC-USDT-SWAP")
            .put("ctType", "linear").put("settleCcy", "USDT").put("ctValCcy", "BTC")
            .put("ctVal", "0.01").put("lotSz", "0.01").put("minSz", "0.01"); }
    ObjectNode ticker() { return mapper.createObjectNode().put("instId", "BTC-USDT-SWAP")
            .put("last", "60000").put("datetime", now.toString()); }
    @Test void roundsDownWithoutExceedingStartupNotional() {
        assertEquals(0, new BigDecimal("0.16").compareTo(QuantNotionalSizing.contracts(new BigDecimal("100"), instrument(), ticker(), now)));
        assertEquals(0, new BigDecimal("0.01").compareTo(QuantNotionalSizing.contracts(new BigDecimal("6"), instrument(), ticker(), now)));
        ObjectNode eth = instrument().put("instId", "ETH-USDT-SWAP").put("ctValCcy", "ETH").put("ctVal", "0.1");
        assertEquals(0, new BigDecimal("0.33").compareTo(QuantNotionalSizing.contracts(new BigDecimal("100"), eth, ticker().put("instId", "ETH-USDT-SWAP").put("last", "3000"), now)));
    }
    @Test void refusesBelowMinimumOverCapBadMetadataAndStalePrices() {
        for (String amount : new String[]{"0.1", "5.999", "1000000"})
            assertThrows(ResponseStatusException.class, () -> QuantNotionalSizing.contracts(new BigDecimal(amount), instrument(), ticker(), now));
        for (ObjectNode bad : new ObjectNode[]{ticker().put("last", "0"), ticker().put("datetime", now.minusSeconds(31).toString()),
                ticker().put("datetime", now.plusSeconds(6).toString()), ticker().put("datetime", "invalid"), ticker().put("instId", "ETH-USDT-SWAP")})
            assertThrows(ResponseStatusException.class, () -> QuantNotionalSizing.contracts(new BigDecimal("100"), instrument(), bad, now));
        for (String key : new String[]{"ctVal", "lotSz", "minSz", "ctValCcy"}) {
            ObjectNode bad = instrument(); bad.remove(key);
            assertThrows(ResponseStatusException.class, () -> QuantNotionalSizing.contracts(new BigDecimal("100"), bad, ticker(), now));
        }
    }
    @Test void appliesVerifiedContractMultiplierAndDefaultsAbsentMultiplierToOne() {
        assertEquals(0, new BigDecimal("0.16").compareTo(QuantNotionalSizing.contracts(
                new BigDecimal("100"), instrument(), ticker(), now)));
        assertEquals(0, new BigDecimal("0.08").compareTo(QuantNotionalSizing.contracts(
                new BigDecimal("100"), instrument().put("ctMult", "2"), ticker(), now)));
        assertThrows(ResponseStatusException.class, () -> QuantNotionalSizing.contracts(
                new BigDecimal("100"), instrument().put("ctMult", "0"), ticker(), now));
    }
}
