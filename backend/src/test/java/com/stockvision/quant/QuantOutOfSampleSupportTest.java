package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockvision.crypto.Candle;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class QuantOutOfSampleSupportTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void digestContractMatchesThePythonQuantServiceFixtureVectors() {
        var instrument = mapper.createObjectNode().put("instId", "BTC-USDT-SWAP")
                .put("ctVal", new BigDecimal("0.01")).put("ctValCcy", "BTC")
                .put("settleCcy", "USDT").put("ctType", "linear").put("state", "live")
                .put("tickSz", new BigDecimal("0.1")).put("lotSz", new BigDecimal("0.01"))
                .put("minSz", new BigDecimal("0.01"));
        var parameters = mapper.createObjectNode().put("fast_window", 5).put("slow_window", 20);
        var candles = List.of(new Candle("2026-01-01T00:00:00+00:00",
                new BigDecimal("60000"), new BigDecimal("60010"), new BigDecimal("59990"),
                new BigDecimal("60001"), "100", "6000000", true));
        assertEquals("8327302df94812332ef05a67be06ebe1f594bd358243389aa5f2f00ee545d674",
                QuantOutOfSampleSupport.instrumentDigest(instrument, mapper));
        assertEquals("a46cf674672cdbe295478b319e537530ea33f28f29382e744c8190d778585cb5",
                QuantOutOfSampleSupport.candlesDigest(candles, mapper));
        assertEquals("a5004b73c86841d9e92eb34d156063e82eb0e6c0efc9010c44d8c774e30670c1",
                QuantOutOfSampleSupport.parameterDigest(parameters, mapper));
        assertEquals("342808d3b9c15389d1dbd57fb3d57aa688d4e3d24a1e1e628fc4f2954d2fe7c8",
                QuantOutOfSampleSupport.inputDigest("development", "a".repeat(64),
                        QuantOutOfSampleSupport.parameterDigest(parameters, mapper),
                        QuantOutOfSampleSupport.candlesDigest(candles, mapper),
                        QuantOutOfSampleSupport.instrumentDigest(instrument, mapper), mapper));
    }
}
