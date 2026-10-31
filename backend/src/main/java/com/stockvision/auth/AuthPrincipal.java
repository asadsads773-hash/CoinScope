package com.stockvision.auth;

import java.io.Serializable;
import java.security.Principal;
import com.fasterxml.jackson.annotation.JsonIgnore;

/** The session contains identity only; passwords and password hashes stay out of it. */
public record AuthPrincipal(String username, String accountId) implements Principal, Serializable {
    @Override @JsonIgnore public String getName() { return username; }
}
