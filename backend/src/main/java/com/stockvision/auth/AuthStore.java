package com.stockvision.auth;

import jakarta.annotation.PostConstruct;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@Service
public class AuthStore {
    static final String GUEST_USERNAME = "guest";
    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    private final String bootstrapUsername;
    private final String bootstrapPassword;
    private final String guestPassword;
    private final String dummyHash;
    private final TransactionTemplate authTransactions;

    public AuthStore(@Qualifier("authJdbcTemplate") JdbcTemplate jdbc, PasswordEncoder encoder,
            @Qualifier("authTransactionManager") PlatformTransactionManager transactionManager,
            @Value("${coinscope.auth.bootstrap-username:}") String username,
            @Value("${coinscope.auth.bootstrap-password:}") String password,
            @Value("${coinscope.auth.guest-password:}") String guestPassword) {
        this.jdbc = jdbc; this.encoder = encoder;
        authTransactions = new TransactionTemplate(transactionManager);
        bootstrapUsername = username.trim(); bootstrapPassword = password;
        this.guestPassword = guestPassword;
        dummyHash = encoder.encode(UUID.randomUUID().toString());
    }

    @PostConstruct
    void initialize() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS coinscope_auth_user (
                username VARCHAR(64) NOT NULL PRIMARY KEY,
                account_id CHAR(36) NOT NULL UNIQUE,
                password_hash VARCHAR(100) NOT NULL
            ) ENGINE=InnoDB
            """);
        if (GUEST_USERNAME.equalsIgnoreCase(bootstrapUsername)) {
            throw new IllegalStateException("AUTH_BOOTSTRAP_USERNAME cannot use the reserved guest username.");
        }
        if (!bootstrapPassword.isEmpty() && (!bootstrapUsername.matches("[a-z0-9][a-z0-9_.-]{2,63}")
                || !isConfiguredPasswordValid(bootstrapPassword))) {
            throw new IllegalStateException("AUTH_BOOTSTRAP_USERNAME must contain 3-64 lowercase letters, digits, _, . or -; AUTH_BOOTSTRAP_PASSWORD must have at least 12 characters and at most 72 UTF-8 bytes.");
        }
        if (!guestPassword.isEmpty() && !isConfiguredPasswordValid(guestPassword)) {
            throw new IllegalStateException("AUTH_GUEST_PASSWORD must have at least 12 characters and at most 72 UTF-8 bytes.");
        }
        if (!bootstrapPassword.isEmpty()) ensureAccount(bootstrapUsername, bootstrapPassword);
        if (!guestPassword.isEmpty()) ensureAccount(GUEST_USERNAME, guestPassword);
        else if (find(GUEST_USERNAME).isPresent()) {
            jdbc.update("DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME=?", GUEST_USERNAME);
        }
    }

    private void ensureAccount(String username, String password) {
        Optional<User> existing = find(username);
        if (existing.isEmpty()) {
            jdbc.update("INSERT IGNORE INTO coinscope_auth_user(username,account_id,password_hash) VALUES (?,?,?)",
                    username, UUID.randomUUID().toString(), encoder.encode(password));
            existing = find(username);
        }
        if (existing.isPresent() && !encoder.matches(password, existing.get().hash())) {
            String hash = encoder.encode(password);
            authTransactions.executeWithoutResult(status -> {
                jdbc.update("UPDATE coinscope_auth_user SET password_hash=? WHERE username=?", hash, username);
                jdbc.update("DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME=?", username);
            });
        }
    }

    public boolean configured() {
        if (guestPassword.isEmpty()) {
            return Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT COUNT(*) > 0 FROM coinscope_auth_user WHERE username<>?", Boolean.class, GUEST_USERNAME));
        }
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT COUNT(*) > 0 FROM coinscope_auth_user", Boolean.class));
    }

    Optional<String> operatorAccountId() {
        return find(bootstrapUsername).map(User::accountId);
    }

    public Optional<AuthPrincipal> authenticate(String username, String password) {
        Optional<User> user = username == null || username.length() > 64 ? Optional.empty() : find(username)
                .filter(value -> !guestPassword.isEmpty() || !GUEST_USERNAME.equalsIgnoreCase(value.username()));
        String hash = user.map(User::hash).orElse(dummyHash);
        boolean validInput = password != null && passwordBytes(password) <= 72;
        boolean valid = encoder.matches(validInput ? password : "", hash);
        return validInput && valid ? user.map(value -> new AuthPrincipal(value.username(), value.accountId())) : Optional.empty();
    }

    private Optional<User> find(String username) {
        return jdbc.query("SELECT username,account_id,password_hash FROM coinscope_auth_user WHERE username=?",
                (rs, row) -> new User(rs.getString(1), rs.getString(2), rs.getString(3)), username).stream().findFirst();
    }

    private static boolean isConfiguredPasswordValid(String password) {
        return password.length() >= 12 && passwordBytes(password) <= 72;
    }

    private static int passwordBytes(String value) { return value.getBytes(StandardCharsets.UTF_8).length; }
    private record User(String username, String accountId, String hash) {}
}
