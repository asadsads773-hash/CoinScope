package com.stockvision.crypto;

import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Creates only the six new price-behavior research tables; never alters trading tables. */
@Component
class PriceBehaviorResearchSchema {
    static final String MIGRATION = "db/migration/V12_22__price_behavior_research.sql";
    private final JdbcTemplate jdbc;

    PriceBehaviorResearchSchema(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    void initialize() {
        for (String statement : ddl().split(";")) {
            if (!statement.isBlank()) jdbc.execute(statement);
        }
        ensureColumn("price_behavior_task", "input_json", "LONGTEXT NULL");
        ensureColumn("price_behavior_task", "attempt", "INT NOT NULL DEFAULT 0");
        ensureColumn("price_behavior_task", "max_attempts", "INT NOT NULL DEFAULT 3");
        ensureColumn("price_behavior_task", "recovery_count", "INT NOT NULL DEFAULT 0");
        ensureColumn("price_behavior_task", "lease_owner", "VARCHAR(128) NULL");
        ensureColumn("price_behavior_task", "lease_until_ms", "BIGINT NULL");
        ensureColumn("price_behavior_observation", "evaluation_revision", "INT NOT NULL DEFAULT 1");
        ensureColumn("price_behavior_observation", "correction_count", "INT NOT NULL DEFAULT 0");
    }

    private void ensureColumn(String table, String column, String definition) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
                WHERE LOWER(TABLE_NAME)=LOWER(?) AND LOWER(COLUMN_NAME)=LOWER(?)
                """, Integer.class, table, column);
        if (count == null || count == 0) {
            try {
                jdbc.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
            } catch (RuntimeException failure) {
                Integer raced = jdbc.queryForObject("""
                        SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
                        WHERE LOWER(TABLE_NAME)=LOWER(?) AND LOWER(COLUMN_NAME)=LOWER(?)
                        """, Integer.class, table, column);
                if (raced == null || raced == 0) throw failure;
            }
        }
    }

    static String ddl() {
        try {
            return new ClassPathResource(MIGRATION).getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalStateException("Missing price behavior migration: " + MIGRATION, failure);
        }
    }
}
