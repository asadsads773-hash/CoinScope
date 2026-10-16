package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.stockvision.common.ApiExceptionHandler;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class WatchlistControllerTest {
    private static final String OWNER = "5a598188-4fe7-419f-96c9-86e51db0e2a1";
    private WatchlistRegistry registry;
    private MockMvc mvc;
    private WatchlistRegistry.Snapshot snapshot;

    @BeforeEach void setup() {
        registry = mock(WatchlistRegistry.class);
        snapshot = new WatchlistRegistry.Snapshot(List.of("BTC-USDT", "BTC-USDT-SWAP"), 3,
                Map.of("scope", "ALL_AVAILABLE", "enabled", true, "jobs", List.of()));
        when(registry.snapshot(anyString())).thenReturn(snapshot);
        when(registry.migrate(anyString(), anyList())).thenReturn(snapshot);
        when(registry.add(anyString(), anyString())).thenReturn(snapshot);
        when(registry.remove(anyString(), anyString())).thenReturn(snapshot);
        mvc = MockMvcBuilders.standaloneSetup(new WatchlistController(registry))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    @Test void newBrowserReceivesScopedHttpOnlyCookieAndSnapshotWithoutOwnerExposure() throws Exception {
        var response = mvc.perform(get("/api/crypto/watchlist"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.instIds[0]").value("BTC-USDT"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.revision").value(3)).andExpect(jsonPath("$.ownerId").doesNotExist()).andReturn().getResponse();
        String cookie = response.getHeader(HttpHeaders.SET_COOKIE);
        assertNotNull(cookie); assertTrue(cookie.contains("HttpOnly")); assertTrue(cookie.contains("SameSite=Lax"));
        assertTrue(cookie.contains("Path=/api/crypto/watchlist")); assertTrue(cookie.contains("Max-Age=31536000"));
        assertFalse(cookie.contains("Secure"));
        ArgumentCaptor<String> owner = ArgumentCaptor.forClass(String.class); verify(registry).snapshot(owner.capture());
        assertEquals(owner.getValue(), UUID.fromString(owner.getValue()).toString());
        assertTrue(cookie.startsWith(WatchlistController.COOKIE_NAME + "=" + owner.getValue()));
        assertFalse(response.getContentAsString().contains(owner.getValue()));
    }

    @Test void existingCookieKeepsSameOwnerAcrossFrontendPorts() throws Exception {
        for (int port : new int[] {5173, 5174}) {
            mvc.perform(get("/api/crypto/watchlist").cookie(new Cookie(WatchlistController.COOKIE_NAME, OWNER))
                    .with(request -> { request.setServerName("localhost"); request.setServerPort(port); return request; }))
                    .andExpect(status().isOk()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        }
        verify(registry, times(2)).snapshot(OWNER);
    }

    @Test void malformedCookieIsReplacedAndHttpsUsesSecureFlag() throws Exception {
        var response = mvc.perform(get("/api/crypto/watchlist").secure(true)
                .cookie(new Cookie(WatchlistController.COOKIE_NAME, "not-an-account"))).andExpect(status().isOk()).andReturn().getResponse();
        assertTrue(response.getHeader(HttpHeaders.SET_COOKIE).contains("Secure"));
        verify(registry).snapshot(argThat(owner -> !"not-an-account".equals(owner) && owner.length() == 36));
    }

    @Test void migrationPassesExactMarketsAndDeletionOnlyRemovesRequestedVariant() throws Exception {
        Cookie cookie = new Cookie(WatchlistController.COOKIE_NAME, OWNER);
        mvc.perform(post("/api/crypto/watchlist/migrate").cookie(cookie).contentType("application/json")
                .content("{\"instIds\":[\"BTC-USDT\",\"BTC-USDT-SWAP\"]}")).andExpect(status().isOk());
        verify(registry).migrate(OWNER, List.of("BTC-USDT", "BTC-USDT-SWAP"));
        mvc.perform(delete("/api/crypto/watchlist/BTC-USDT-SWAP").cookie(cookie)).andExpect(status().isOk());
        verify(registry).remove(OWNER, "BTC-USDT-SWAP"); verify(registry, never()).remove(OWNER, "BTC-USDT");
        mvc.perform(post("/api/crypto/watchlist/BTC-USDT-SWAP").cookie(cookie)).andExpect(status().isOk());
        verify(registry).add(OWNER, "BTC-USDT-SWAP");
    }

    @Test void malformedMigrationBodiesNeverReachPersistence() throws Exception {
        for (String body : List.of("{}", "[]", "{\"instIds\":null}", "{\"instIds\":[1]}",
                "{\"instIds\":[],\"ownerId\":\"caller-selected\"}", "{ broken")) {
            mvc.perform(post("/api/crypto/watchlist/migrate").contentType("application/json").content(body))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(registry);
    }

    @Test void providerErrorsStayReadableAndDoNotRequestDeletion() throws Exception {
        when(registry.add(OWNER, "ETH-USDT")).thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "交易所行情暂不可用。"));
        mvc.perform(post("/api/crypto/watchlist/ETH-USDT").cookie(new Cookie(WatchlistController.COOKIE_NAME, OWNER)))
                .andExpect(status().isBadGateway()).andExpect(jsonPath("$.detail").value("交易所行情暂不可用。"));
        verify(registry, never()).remove(anyString(), anyString());
    }
}
