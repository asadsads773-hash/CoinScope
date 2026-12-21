package com.stockvision.crypto;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class PriceBehaviorMigrationTest {
    @Test
    void releaseMigrationIsIdempotentAndKeepsExistingRows() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:price-behavior-migration-" + System.nanoTime()
                        + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        PriceBehaviorResearchSchema schema = new PriceBehaviorResearchSchema(jdbc);
        schema.initialize();
        jdbc.update("""
                INSERT INTO price_behavior_task(task_id,task_type,owner_username,owner_account_id,idempotency_key,
                  request_digest,input_digest,algorithm_version,parameters_json,status,progress,created_at_ms,updated_at_ms)
                VALUES('pb-1','PRICE_BEHAVIOR','operator','account-1','key-1',REPEAT('a',64),REPEAT('b',64),
                  'price-behavior-v1','{}','SUCCEEDED',100,1,1)
                """);
        schema.initialize();
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM price_behavior_task", Integer.class));
        assertEquals(6, jdbc.queryForObject("""
                SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES
                WHERE TABLE_NAME IN ('PRICE_BEHAVIOR_TASK','PRICE_BEHAVIOR_TASK_EVENT',
                  'PRICE_BEHAVIOR_TYPE_SETTING','PRICE_BEHAVIOR_OBSERVATION',
                  'PRICE_BEHAVIOR_OBSERVATION_REVISION','PRICE_BEHAVIOR_TASK_SAMPLE')
                """, Integer.class));
    }
}
