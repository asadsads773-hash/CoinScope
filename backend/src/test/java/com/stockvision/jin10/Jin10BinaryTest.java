package com.stockvision.jin10;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;

import org.junit.jupiter.api.Test;

class Jin10BinaryTest {
    @Test
    void readsGatewayKeyFromHandshake() {
        byte[] handshake = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                .putInt((int) 2_894_697_890L).array();
        assertThat(Jin10Binary.keyOf(handshake)).isEqualTo("2894697890");
    }

    @Test
    void xorRoundTrips() {
        byte[] plain = "hello-jin10".getBytes();
        byte[] encrypted = Jin10Binary.xor(plain, "1234567890");
        assertThat(encrypted).isNotEqualTo(plain);
        assertThat(Jin10Binary.xor(encrypted, "1234567890")).isEqualTo(plain);
    }

    @Test
    void sealsAndOpensLoginRequest() {
        byte[] plain = new Jin10Binary.Writer().i8(7).string("Guest102818461").u8(0).toByteArray();
        byte[] sealed = Jin10Binary.sealLoginRequest(plain, "1796579724");
        assertThat(sealed).hasSize(plain.length + 4);
        assertThat(Jin10Binary.openLoginResponse(sealed)).isEqualTo(plain);
    }

    @Test
    void parsesAdvancedQuote() {
        byte[] body = new Jin10Binary.Writer()
                .string("XAUUSD.GOODS")
                .i64(3_518_500_000L) // last 3518.5
                .i64(3_518_500_000L) // bid
                .i64(3_518_600_000L) // ask
                .i64(113_300L) // volume
                .i64(3_574_910_000L) // high
                .i64(3_558_550_000L) // open
                .i64(3_512_620_000L) // low
                .i64(3_555_790_000L) // prev close
                .i64(0L) // turnover
                .u32(1_795_594_014L) // ts
                .toByteArray();

        Jin10Quote quote = Jin10QuoteGateway.readAdvancedQuote(new Jin10Binary.Reader(body));

        assertThat(quote).isNotNull();
        assertThat(quote.code()).isEqualTo("XAUUSD.GOODS");
        assertThat(quote.last()).isEqualByComparingTo("3518.5");
        assertThat(quote.bid()).isEqualByComparingTo("3518.5");
        assertThat(quote.ask()).isEqualByComparingTo("3518.6");
        assertThat(quote.prevClose()).isEqualByComparingTo("3555.79");
        assertThat(quote.change()).isEqualByComparingTo("-37.29");
        assertThat(quote.volume()).isEqualTo(113_300L);
        assertThat(quote.datetime()).isEqualTo("2026-11-25 16:06:54");
    }

    @Test
    void parsesShortQuoteKeepingExistingFields() {
        Jin10Quote existing = new Jin10Quote("EURUSD.NY$", null, 0,
                new java.math.BigDecimal("1.0937"), new java.math.BigDecimal("1.09370"),
                new java.math.BigDecimal("1.09382"), new java.math.BigDecimal("1.09641"),
                new java.math.BigDecimal("1.09664"), new java.math.BigDecimal("1.09308"),
                new java.math.BigDecimal("1.09641"), new java.math.BigDecimal("0"),
                new java.math.BigDecimal("0"), 36_405);
        byte[] body = new Jin10Binary.Writer()
                .string("EURUSD.NY$")
                .u32(1_795_594_014L)
                .i64(1_093_720L)
                .i64(1_096_410L)
                .toByteArray();

        Jin10Quote quote = Jin10QuoteGateway.readShortQuote(new Jin10Binary.Reader(body), Map.of(existing.code(), existing));

        assertThat(quote).isNotNull();
        assertThat(quote.last()).isEqualByComparingTo("1.09372");
        assertThat(quote.bid()).isEqualByComparingTo("1.09370");
        assertThat(quote.open()).isEqualByComparingTo("1.09641");
        assertThat(quote.volume()).isEqualTo(36_405L);
    }
}
