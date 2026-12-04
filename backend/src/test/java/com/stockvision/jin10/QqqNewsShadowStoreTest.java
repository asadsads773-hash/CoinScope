package com.stockvision.jin10;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

class QqqNewsShadowStoreTest {
    @Test void preservesSeparatePublicationAndReceiptAndDoesNotArchiveLockedFields() throws Exception {
        var mapper = new ObjectMapper();
        var jdbc = mock(JdbcTemplate.class);
        var store = new QqqNewsShadowStore(jdbc, mapper, true);
        try {
            var packet = mapper.createObjectNode().put("id", "88001").put("time", "2026-11-26 13:48:00").put("type", 1);
            packet.putObject("data").put("lock", true).put("vip_title", "<b>公开标题</b>")
                    .put("content", "restricted payload").put("consensus", "0.4");
            var receipt = Instant.parse("2026-11-26T05:48:01Z");
            store.acceptNews(packet, false, receipt);
            store.observeDemoOpening("XAU-USDT-SWAP", "4H", "xau-test-id", receipt);
            store.observeDemoOpening("ETH-USDT-SWAP", "1H", "eth-test-id", receipt);
            store.observeDemoOpening("ABC-USDT-SWAP", "15m", "new-market-test-id", receipt);
            store.observeDemoOpening("SOL-USDT-SWAP", "15m", "removed-test-id", receipt);
            store.observeDemoOpening("BTC-USDT-SWAP", "5m", "unsupported-bar-id", receipt);
            store.start();
            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<Object[]>> arguments = ArgumentCaptor.forClass(List.class);
            verify(jdbc, timeout(2500)).batchUpdate(org.mockito.ArgumentMatchers.contains("INSERT INTO qqq_news_inbox"), arguments.capture());
            assertThat(arguments.getValue()).hasSize(4);
            Object[] row = arguments.getValue().getFirst();
            assertThat(row[0]).isEqualTo("LIVE");
            assertThat(row[3]).isEqualTo(Instant.parse("2026-11-26T05:48:00Z").toEpochMilli());
            assertThat(row[4]).isEqualTo(receipt.toEpochMilli());
            assertThat(row[5].toString()).contains("公开标题").doesNotContain("restricted payload", "consensus", "<b>");
            assertThat(arguments.getValue().subList(1, 4)).allSatisfy(opening -> assertThat(opening[0]).isEqualTo("OPEN"));
            assertThat(arguments.getValue().get(1)[5].toString()).contains("XAU-USDT-SWAP", "4H");
            assertThat(arguments.getValue().get(2)[5].toString()).contains("ETH-USDT-SWAP", "1H");
            assertThat(arguments.getValue().get(3)[5].toString()).contains("ABC-USDT-SWAP", "15m");
        } finally {
            store.close();
        }
        assertThat(QqqNewsShadowStore.published("2026-02-30 12:00:00")).isNull();
    }
}
