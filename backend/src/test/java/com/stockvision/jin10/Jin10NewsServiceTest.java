package com.stockvision.jin10;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class Jin10NewsServiceTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test void guestHandshakeAndPublicHistoryUseTheAdvertisedWireFormat() throws Exception {
        byte[] handshake = new Jin10Binary.Writer().u32(0).u32(34).u32(12).toByteArray();
        String key = Jin10FlashProtocol.sessionKey(handshake);
        assertThat(key).isEqualTo("412.3");

        var login = new Jin10Binary.Reader(Jin10Binary.xor(Jin10FlashProtocol.guestLogin(key), key));
        assertThat(login.u16()).isEqualTo(Jin10FlashProtocol.LOGIN);
        assertThat(login.u32()).isZero();
        assertThat(login.string()).isEmpty();
        assertThat(login.string()).isEqualTo("others");
        assertThat(login.u32()).isZero();
        assertThat(login.string()).isEqualTo("web");

        ObjectNode item = flash("2001", "2026-11-26 12:00:00");
        byte[] history = new Jin10Binary.Writer().u16(Jin10FlashProtocol.HISTORY).u32(1)
                .string(item.toString()).u32(1).toByteArray();
        var frame = Jin10FlashProtocol.decode(Jin10Binary.xor(history, key), key, mapper);
        assertThat(frame.fullHistory()).isTrue();
        assertThat(frame.data().get(0)).isEqualTo(item);
    }

    @Test void preservesLongParagraphsAndAppliesRevisionsAndRemovalsWithoutDuplicates() {
        var feed = new Jin10NewsFeed();
        String paragraph = "整段正文".repeat(240);
        ObjectNode first = flash("9001", "2026-11-26 12:05:00");
        first.withObject("/data").put("content", "<p>" + paragraph + "</p><br/>末行 &amp; &#169;<script>ignored</script>");
        first.putArray("remark").addObject().put("content", "补充说明 3 < 4 > 2");
        first.withArray("remark").addObject().put("lock", true).put("content", "隐藏说明");
        ObjectNode older = flash("9000", "2026-11-26 12:04:00");

        assertThat(feed.history(new Jin10FlashProtocol.Message(Jin10FlashProtocol.HISTORY,
                mapper.createArrayNode().add(older).add(first), true))).isTrue();
        assertThat(feed.latest().items()).extracting(Jin10NewsFeed.Item::id).containsExactly("9001", "9000");
        assertThat(feed.latest().items().getFirst().content()).isEqualTo(paragraph + "\n\n末行 & ©\n\n补充说明 3 < 4 > 2");
        assertThat(feed.event(first)).isFalse();
        ObjectNode edit = mapper.createObjectNode().put("id", "9001").put("action", 2);
        edit.putObject("data").put("title", "更正标题");
        assertThat(feed.event(edit)).isTrue();
        assertThat(feed.latest().items().getFirst().title()).isEqualTo("更正标题");
        assertThat(feed.latest().items().getFirst().content()).endsWith("补充说明 3 < 4 > 2");
        assertThat(feed.event(mapper.createObjectNode().put("id", "9001").put("action", 3))).isTrue();
        assertThat(feed.latest().items()).extracting(Jin10NewsFeed.Item::id).containsExactly("9000");
        feed.connected(true);
        feed.connected(false);
        assertThat(feed.latest().ready()).isTrue();
        assertThat(feed.latest().items()).hasSize(1);
    }

    @Test void retainsCalendarFiguresAndLinksToPublicOriginalWithoutExposingLockedBody() {
        var feed = new Jin10NewsFeed();
        ObjectNode calendar = flash("2010", "2026-11-26T04:09:00.000Z").put("type", 1);
        calendar.withObject("/data").remove("content");
        calendar.withObject("/data").put("name", "公布数据").put("previous", "5%").put("consensus", 0).putNull("actual");
        feed.event(calendar);
        assertThat(feed.latest().items().getFirst().title()).isEqualTo("公布数据");
        assertThat(feed.latest().items().getFirst().time()).isEqualTo("2026-11-26 12:09:00");
        assertThat(feed.latest().items().getFirst().content()).isEqualTo("前值 5%　预期 0　公布 —");
        ObjectNode locked = flash("2011", "2026-11-26 12:10:00");
        locked.withObject("/data").put("lock", true).put("vip_title", "公开标题").put("vip_desc", "公开摘要")
                .put("content", "受限正文");
        feed.event(locked);
        var item = feed.latest().items().getFirst();
        assertThat(item.title()).isEqualTo("公开标题");
        assertThat(item.content()).isEqualTo("公开摘要");
        assertThat(item.url()).isEqualTo("https://flash.jin10.com/detail/2011");
    }

    @Test void startsSseWithSnapshotAndNoCache() throws Exception {
        var service = new Jin10NewsService(new ObjectMapper().findAndRegisterModules(), false);
        try {
            var mvc = MockMvcBuilders.standaloneSetup(new Jin10NewsController(service)).build();
            var result = mvc.perform(get("/api/jin10/news/stream?limit=30"))
                    .andExpect(status().isOk()).andExpect(request().asyncStarted())
                    .andExpect(header().string("Cache-Control", "no-store")).andReturn();
            await(() -> result.getResponse().getContentAsString(StandardCharsets.UTF_8).contains("event:feed"));
            assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).contains("\"items\":[]", "retry:3000");
        } finally {
            service.close();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "JIN10_LIVE_NEWS", matches = "true")
    void signedOutWebSocketReceivesPublicHistoryFromJin10() throws Exception {
        var service = new Jin10NewsService(mapper, true);
        try {
            service.start();
            await(() -> service.news(12).connected() && service.news(12).ready());
            assertThat(service.news(12).items()).isNotEmpty().hasSizeLessThanOrEqualTo(12);
            assertThat(service.news(12).items().getFirst().time()).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}");
        } finally {
            service.close();
        }
    }

    private ObjectNode flash(String id, String time) {
        ObjectNode row = mapper.createObjectNode().put("id", id).put("time", time).put("type", 0).put("action", 1);
        row.putObject("data").put("content", "正文");
        return row;
    }

    private static void await(java.util.concurrent.Callable<Boolean> condition) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (!condition.call() && Instant.now().isBefore(deadline)) Thread.sleep(50);
        assertThat(condition.call()).isTrue();
    }
}
