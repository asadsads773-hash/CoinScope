package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.stockvision.common.TransientReadException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class CryptoInstrumentAvailabilityServiceTest {
    private static final String PATH = "/api/v5/public/instruments";
    private static final Map<String, String> SPOT = Map.of("instType", "SPOT");
    private static final Map<String, String> SWAP = Map.of("instType", "SWAP");
    private final ObjectMapper mapper = new ObjectMapper();
    private final OkxPublicClient client = mock(OkxPublicClient.class);
    private Instant now = Instant.parse("2026-11-24T00:00:00Z");
    private final CryptoInstrumentAvailabilityService service = new CryptoInstrumentAvailabilityService(client, new Clock() {
        public Instant instant() { return now; }
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    });

    @Test void matchesExactIdsAndTypesWithoutSymbolExceptions() throws Exception {
        when(client.get(PATH, SPOT)).thenReturn(rows("SPOT", "BTC-USDT", "SPYX-USDT", "QQQ-USDC", "XAUT-USDT"));
        when(client.get(PATH, SWAP)).thenReturn(rows("SWAP", "BTC-USDT-SWAP", "SPY-USDT-SWAP", "QQQ-USDT-SWAP", "XAU-USDT-SWAP"));
        var mvc = MockMvcBuilders.standaloneSetup(new CryptoInstrumentAvailabilityController(service)).build();
        mvc.perform(get("/api/crypto/instrument-availability")
                        .param("instIds", "spy-usdt,SPY-USDT-SWAP,QQQ-USDT,QQQ-USDT-SWAP,BTC-USDT,XAUT-USDT,XAU-USDT-SWAP"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$['SPY-USDT']").value("missing"))
                .andExpect(jsonPath("$['QQQ-USDT']").value("missing"))
                .andExpect(jsonPath("$['SPY-USDT-SWAP']").value("available"))
                .andExpect(jsonPath("$['QQQ-USDT-SWAP']").value("available"))
                .andExpect(jsonPath("$['BTC-USDT']").value("available"))
                .andExpect(jsonPath("$['XAUT-USDT']").value("available"))
                .andExpect(jsonPath("$['XAU-USDT-SWAP']").value("available"));
        verify(client, times(1)).get(PATH, SPOT);
        verify(client, times(1)).get(PATH, SWAP);
    }

    @Test void upstreamFailureOnlyAffectsItsMarketAndAListingCanAppearWithoutCodeChanges() {
        when(client.get(PATH, SPOT))
                .thenThrow(new TransientReadException("timeout"))
                .thenReturn(rows("SPOT", "BTC-USDT"), rows("SPOT", "BTC-USDT", "SPY-USDT"));
        when(client.get(PATH, SWAP)).thenReturn(rows("SWAP", "SPY-USDT-SWAP"));
        String ids = "SPY-USDT,SPY-USDT-SWAP";
        assertEquals(Map.of("SPY-USDT", "unavailable", "SPY-USDT-SWAP", "available"), service.getAvailability(ids));
        now = now.plusSeconds(6);
        assertEquals("missing", service.getAvailability(ids).get("SPY-USDT"));
        assertEquals("missing", service.getAvailability(ids).get("SPY-USDT"));
        verify(client, times(2)).get(PATH, SPOT);
        verify(client, times(1)).get(PATH, SWAP);
        now = now.plusSeconds(61);
        assertEquals("available", service.getAvailability(ids).get("SPY-USDT"));
    }

    @Test void emptyInvalidAndInactiveCatalogsDoNotAdvertiseUnconfirmedInstruments() {
        var inactive = rows("SPOT", "SPY-USDT");
        ((com.fasterxml.jackson.databind.node.ObjectNode) inactive.get(0)).put("state", "preopen");
        when(client.get(PATH, SPOT)).thenReturn(mapper.createArrayNode(), rows("SWAP", "SPY-USDT"), inactive);
        assertEquals("unavailable", service.getAvailability("SPY-USDT").get("SPY-USDT"));
        now = now.plusSeconds(6);
        assertEquals("unavailable", service.getAvailability("SPY-USDT").get("SPY-USDT"));
        now = now.plusSeconds(6);
        assertEquals("inactive", service.getAvailability("SPY-USDT").get("SPY-USDT"));
    }

    @Test void malformedBatchesDoNotCallTheProvider() {
        for (String invalid : List.of("", "BTC-USDT,", "BTC-USDT,SOL-USDT", "BTC-USDT?X=1", "BTC-USDT,".repeat(32) + "ETH-USDT")) {
            assertEquals(HttpStatus.BAD_REQUEST,
                    assertThrows(ResponseStatusException.class, () -> service.getAvailability(invalid)).getStatusCode());
        }
        verifyNoInteractions(client);
    }

    private ArrayNode rows(String type, String... ids) {
        var rows = mapper.createArrayNode();
        for (String id : ids) rows.addObject().put("instType", type).put("instId", id).put("state", "live");
        return rows;
    }
}
