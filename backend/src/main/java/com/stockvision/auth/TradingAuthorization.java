package com.stockvision.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

/** The server has one exchange credential set, so only its configured operator may use it. */
@Component
public final class TradingAuthorization {
    private final String operatorUsername;

    public TradingAuthorization(@Value("${coinscope.auth.bootstrap-username:}") String operatorUsername) {
        this.operatorUsername = operatorUsername.trim();
    }

    public boolean canTrade(Authentication authentication) {
        return authentication != null && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof AuthPrincipal principal && canTrade(principal);
    }

    public boolean canTrade(AuthPrincipal principal) {
        return principal != null && !operatorUsername.isEmpty() && operatorUsername.equals(principal.username());
    }
}
