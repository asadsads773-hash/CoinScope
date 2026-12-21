package com.stockvision.research;

/** Identity frozen with a research job; never carries trading credentials. */
public record ResearchPrincipal(String username, String accountId) {
    public ResearchPrincipal {
        if (username == null || username.isBlank() || accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("Research principal is required.");
        }
    }

    public static ResearchPrincipal scheduler() {
        return new ResearchPrincipal("system-scheduler", "research-scheduler");
    }
}
