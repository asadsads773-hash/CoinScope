package com.stockvision.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

/** Guests can operate the shared demo account. The operator controls real trading. */
@Component
public final class TradingAuthorization {
    static final String LIVE_STATE_PATH = "/api/quant/live/state";
    static final String LIVE_WATCHLIST_PATH = "/api/quant/live/watchlist";
    static final String REAL_STATE_PATH = "/api/quant/real/state";
    private final String operatorUsername;

    public TradingAuthorization(@Value("${coinscope.auth.bootstrap-username:}") String operatorUsername) {
        this.operatorUsername = operatorUsername.trim();
    }

    public boolean canTrade(Authentication authentication) {
        return authentication != null && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof AuthPrincipal principal && canTrade(principal);
    }

    public boolean canTrade(AuthPrincipal principal) {
        return principal != null && !isGuest(principal) && operatorUsername.equals(principal.username());
    }

    boolean canTradeDemo(Authentication authentication) {
        return authentication != null && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof AuthPrincipal principal
                && (canTrade(principal) || !operatorUsername.isEmpty() && isGuest(principal));
    }

    static boolean isGuest(AuthPrincipal principal) {
        return AuthStore.GUEST_USERNAME.equalsIgnoreCase(principal.username());
    }
}
