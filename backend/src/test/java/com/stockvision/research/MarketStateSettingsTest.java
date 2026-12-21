package com.stockvision.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class MarketStateSettingsTest {
    private JdbcTemplate jdbc;
    private MarketStateSettings settings;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:market-settings-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        settings = new MarketStateSettings(jdbc);
        settings.initialize();
        settings.initialize();
    }

    @Test
    void allFourMarketsDefaultEnabledAndSurviveReinitialization() {
        assertEquals(4, settings.settings().size());
        for (String market : ResearchMarkets.ALL) assertTrue(settings.isEnabled(market));
        assertFalse(settings.isEnabled("ETH-USDT-SWAP"));
    }

    @Test
    void disablingOneMarketPersistsAcrossInstanceAndDoesNotChangeOthers() {
        Instant at = Instant.parse("2026-12-18T12:00:00Z");
        MarketStateSettings.Setting saved = settings.setEnabled("xau-usdt-swap", false, "alice", at);
        assertEquals(ResearchMarkets.XAU, saved.market());
        assertFalse(saved.enabled());
        MarketStateSettings reopened = new MarketStateSettings(jdbc);
        assertFalse(reopened.isEnabled(ResearchMarkets.XAU));
        assertTrue(reopened.isEnabled(ResearchMarkets.BTC));
        assertTrue(reopened.isEnabled(ResearchMarkets.QQQ));
        assertTrue(reopened.isEnabled(ResearchMarkets.SPY));
        assertEquals("alice", reopened.settings().get(1).updatedBy());
        assertEquals(at, reopened.settings().get(1).updatedAt());
        assertTrue(reopened.setEnabled(ResearchMarkets.XAU, true, "bob", at.plusSeconds(5)).enabled());
        assertTrue(reopened.isEnabled(ResearchMarkets.XAU));
        assertEquals("bob", reopened.settings().get(1).updatedBy());
    }

    @Test
    void unknownMarketCannotBePersisted() {
        assertThrows(IllegalArgumentException.class,
                () -> settings.setEnabled("ETH-USDT-SWAP", false, "alice", Instant.now()));
        assertEquals(4, settings.settings().size());
    }
}
