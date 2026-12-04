package com.stockvision.jin10;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * 真实网关联调测试：默认跳过，设置 JIN10_GATEWAY_KEY（可再给 JIN10_GUEST_ID/JIN10_USER_ID）后运行：
 * mvn -Dtest=Jin10QuoteGatewayTest test
 */
@EnabledIfEnvironmentVariable(named = "JIN10_GATEWAY_KEY", matches = ".+")
class Jin10QuoteGatewayTest {
    @Test
    void receivesQuotesFromGateway() throws Exception {
        Jin10Properties properties = new Jin10Properties();
        properties.getGateway().setUrl(env("JIN10_GATEWAY_URL", "ws://118.31.104.116:7201"));
        properties.getGateway().setFallbackUrls(List.of());
        properties.getGateway().setKey(System.getenv("JIN10_GATEWAY_KEY"));
        properties.getGateway().setGuestId(Long.parseLong(env("JIN10_GUEST_ID", "0")));
        properties.getGateway().setUserId(Long.parseLong(env("JIN10_USER_ID", "0")));
        properties.setInstruments(List.of("XAUUSD.GOODS", "EURUSD.NY$", "DXY.NYF"));
        HttpClient http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(8))
                .build();
        Jin10QuoteGateway gateway = new Jin10QuoteGateway(properties, new Jin10GuestAuth(properties, http), http);
        try {
            gateway.start();
            long deadline = System.currentTimeMillis() + 25_000;
            while (System.currentTimeMillis() < deadline && gateway.quoteList().isEmpty()) {
                Thread.sleep(500);
            }
            assertThat(gateway.status().authenticated()).isTrue();
            assertThat(gateway.quoteList()).isNotEmpty();
            assertThat(gateway.quoteList().get(0).last()).isNotNull();
        } finally {
            gateway.close();
        }
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
