package com.stockvision.auth;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

class TradingAuthorizationTest {
    @Test void unconfiguredOperatorNeverGrantsAccessToRetainedUsers() {
        var policy = new TradingAuthorization("  ");
        assertFalse(policy.canTrade(new AuthPrincipal("admin", UUID.randomUUID().toString())));
        assertFalse(policy.canTrade((org.springframework.security.core.Authentication) null));
    }

    @Test void authorityNamesAndUnauthenticatedPrincipalsCannotOverrideTheConfiguredOperator() {
        var policy = new TradingAuthorization("admin");
        var owner = new AuthPrincipal("admin", UUID.randomUUID().toString());
        var viewer = new AuthPrincipal("previous-admin", UUID.randomUUID().toString());
        assertFalse(policy.canTrade(UsernamePasswordAuthenticationToken.unauthenticated(owner, null)));
        assertFalse(policy.canTrade(UsernamePasswordAuthenticationToken.authenticated(viewer, null,
                List.of(new SimpleGrantedAuthority("ROLE_TRADE")))));
        assertTrue(policy.canTrade(UsernamePasswordAuthenticationToken.authenticated(owner, null,
                List.of(new SimpleGrantedAuthority("ROLE_USER")))));
    }
}
