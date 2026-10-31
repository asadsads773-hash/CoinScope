package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.stockvision.common.ApiExceptionHandler;
import com.stockvision.auth.AuthPrincipal;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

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
                .defaultRequest(get("/").principal(UsernamePasswordAuthenticationToken.authenticated(
                        new AuthPrincipal("admin", OWNER), null, List.of())))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    @Test void authenticatedUserOwnsSnapshotWithoutAnonymousCookie() throws Exception {
        var response = mvc.perform(get("/api/crypto/watchlist"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.instIds[0]").value("BTC-USDT"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.revision").value(3)).andExpect(jsonPath("$.ownerId").doesNotExist()).andReturn().getResponse();
        assertNull(response.getHeader(HttpHeaders.SET_COOKIE));
        verify(registry).snapshot(OWNER);
        assertFalse(response.getContentAsString().contains(OWNER));
    }

    @Test void existingCookieKeepsSameOwnerAcrossFrontendPorts() throws Exception {
        for (int port : new int[] {5173, 5174}) {
            mvc.perform(get("/api/crypto/watchlist").cookie(new Cookie("coinscope.watchlist.account", "32d0243d-3f02-4f6a-8ca7-30bf37aa1c51"))
                    .with(request -> { request.setServerName("localhost"); request.setServerPort(port); return request; }))
                    .andExpect(status().isOk()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        }
        verify(registry, times(2)).snapshot(OWNER);
    }

    @Test void anonymousRequestsCannotReadAccountsOrCreateCookies() throws Exception {
        mvc.perform(get("/api/crypto/watchlist").with(request -> { request.setUserPrincipal(null); return request; }))
                .andExpect(status().isUnauthorized()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        verifyNoInteractions(registry);
    }

    @Test void migrationPassesExactMarketsAndDeletionOnlyRemovesRequestedVariant() throws Exception {
        Cookie cookie = new Cookie("coinscope.watchlist.account", OWNER);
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
        mvc.perform(post("/api/crypto/watchlist/ETH-USDT").cookie(new Cookie("coinscope.watchlist.account", OWNER)))
                .andExpect(status().isBadGateway()).andExpect(jsonPath("$.detail").value("交易所行情暂不可用。"));
        verify(registry, never()).remove(anyString(), anyString());
    }
}
