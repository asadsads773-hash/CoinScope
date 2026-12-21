package com.stockvision.quant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

class BtcEventAutomationEligibilityTest {
    @Test
    void btcEventRouteIsExplicitlyUnmanagedAndRejectsLifecycleVersionBinding() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:event-route-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                "sa", ""));
        BtcEventAutomation automation = new BtcEventAutomation(jdbc, new ObjectMapper(),
                mock(QuantBreakoutEventsService.class), mock(QuantLiveService.class));
        automation.setup();
        JsonNode status = automation.status();
        assertEquals("UNMANAGED_EVENT", status.path("managementClass").asText());
        assertFalse(status.path("lifecycleVersionEligible").asBoolean(true));
        assertEquals("UNMANAGED_EVENT", status.path("managementClass").asText());
        ResponseStatusException rejected = assertThrows(ResponseStatusException.class,
                () -> automation.configure("1a027754-7359-4d35-8dd4-c33579c6e501",
                        new ObjectMapper().createObjectNode()
                                .put("lifecycleVersionId", UUID.randomUUID().toString())));
        assertEquals(HttpStatus.BAD_REQUEST, rejected.getStatusCode());
        assertEquals("独立 BTC 事件路线不支持冻结版本绑定；如需版本绑定请使用普通模拟策略启动。",
                rejected.getReason());
    }
}
