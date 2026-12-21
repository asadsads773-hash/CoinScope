package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class AutonomousResearchMigrationTest {
    @Test
    void releaseMigrationIsIdempotentAndMatchesRuntimeTables() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:ai-research-migration-" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE");
        source.setUser("sa");
        JdbcTemplate jdbc = new JdbcTemplate(source);
        String sql = Files.readString(Path.of("..", "release", "v12-31", "migrations",
                "V12_31__ai_autonomous_research.sql"));
        for (int pass = 0; pass < 2; pass++) {
            for (String statement : sql.split(";")) {
                if (!statement.isBlank()) jdbc.execute(statement.trim());
            }
        }
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES
                WHERE TABLE_NAME IN (
                    'QUANT_AI_RESEARCH_RUN','QUANT_AI_RESEARCH_TASK',
                    'QUANT_AI_RESEARCH_EVENT','QUANT_AI_RESEARCH_MODEL_CALL'
                )
                """, Integer.class);
        assertEquals(4, count);
    }
}
