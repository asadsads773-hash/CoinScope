package com.stockvision.quant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockvision.auth.AuthPrincipal;
import com.stockvision.auth.TradingAuthorization;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ResearchStatusControllerTest {
    @Test void requiresOperatorAndRetiresLegacyAccountSnapshots() {
        var healthService = mock(SystemHealthService.class);
        var snapshot = new ObjectMapper().createObjectNode().put("sampledAt", System.currentTimeMillis())
                .put("status", "DEGRADED").put("version", "0.0.1-SNAPSHOT");
        when(healthService.snapshot()).thenReturn(snapshot);
        var c = new ResearchStatusController(new TradingAuthorization("owner"), new ObjectMapper(), healthService);
        assertEquals(403, assertThrows(ResponseStatusException.class, () -> c.retiredAccounts(null)).getStatusCode().value());
        assertEquals(403, assertThrows(ResponseStatusException.class, () -> c.health(null)).getStatusCode().value());
        for (String user : List.of("guest", "regular")) {
            var auth = UsernamePasswordAuthenticationToken.authenticated(new AuthPrincipal(user, "test"), null, List.of());
            assertEquals(403, assertThrows(ResponseStatusException.class, () -> c.retiredAccounts(auth)).getStatusCode().value());
        }
        var owner = UsernamePasswordAuthenticationToken.authenticated(new AuthPrincipal("owner", "test"), null, List.of());
        var retired = c.retiredAccounts(owner);
        assertEquals(410, retired.getStatusCode().value());
        assertEquals("no-store", retired.getHeaders().getCacheControl());
        assertNull(retired.getBody());
        var health = c.health(owner);
        assertEquals("no-store",health.getHeaders().getCacheControl());
        assertTrue(health.getBody().path("heapMax").asLong()>0);
        assertTrue(health.getBody().path("started").asLong()<=health.getBody().path("at").asLong());
        assertEquals("DEGRADED", health.getBody().path("status").asText());
        assertEquals("0.0.1-SNAPSHOT", health.getBody().path("version").asText());
    }
}
