package com.stockvision.storage;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

class MarketHistoryLifecycleTest {
    @Test void retirementIsDurableBlocksCacheWritesAndAdvancesGenerationOnlyOnDeletion() {
        var db = new DriverManagerDataSource("jdbc:h2:mem:lifecycle-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(db);
        var manager = new DataSourceTransactionManager(db);
        var store = new MarketHistoryLifecycle(jdbc, manager);
        store.initialize();
        AtomicInteger writes = new AtomicInteger();
        assertTrue(store.whenActive("BTC-USDT", writes::incrementAndGet));
        assertEquals(0, store.generation("BTC-USDT"));
        store.withLock("BTC-USDT", () -> { store.requestPurge("BTC-USDT", 1); return null; });
        var restarted = new MarketHistoryLifecycle(jdbc, manager);
        assertEquals(List.of("BTC-USDT"), restarted.pendingPurges());
        assertFalse(restarted.whenActive("BTC-USDT", writes::incrementAndGet));
        assertTrue(restarted.whenActive("BTC-USDT-SWAP", writes::incrementAndGet));
        restarted.withLock("BTC-USDT", () -> { restarted.finishPurge("BTC-USDT"); return null; });
        assertFalse(restarted.whenActive("BTC-USDT", writes::incrementAndGet));
        assertEquals(1, restarted.generation("BTC-USDT"));
        restarted.withLock("BTC-USDT", () -> { restarted.reactivate("BTC-USDT"); return null; });
        assertTrue(restarted.whenActive("BTC-USDT", writes::incrementAndGet));
        assertEquals(1, restarted.generation("BTC-USDT"));
        assertEquals(3, writes.get());
    }
}
