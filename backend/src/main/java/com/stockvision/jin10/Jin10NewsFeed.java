package com.stockvision.jin10;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.util.HtmlUtils;

/** The latest public flash records, ordered by their source timestamps. */
final class Jin10NewsFeed {
    static final int MAX_ITEMS = 50;
    private static final Comparator<Item> NEWEST_FIRST = Comparator.comparing(Item::time)
            .thenComparing(Item::id).reversed();
    private static final DateTimeFormatter SHANGHAI_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Shanghai"));
    private final Map<String, ObjectNode> records = new HashMap<>();
    private volatile Snapshot latest = new Snapshot("jin10", null, false, false, List.of());

    record Item(String id, String time, int type, boolean important, String title, String content, String url) {}

    record Snapshot(String source, Instant updatedAt, boolean connected, boolean ready, List<Item> items) {
        Snapshot limit(int requested) {
            int size = Math.max(1, Math.min(requested, items.size()));
            return size >= items.size() ? this : new Snapshot(source, updatedAt, connected, ready, items.subList(0, size));
        }
    }

    Snapshot latest() { return latest; }

    boolean connected(boolean value) {
        if (latest.connected() == value) return false;
        latest = new Snapshot(latest.source(), latest.updatedAt(), value, latest.ready(), latest.items());
        return true;
    }

    boolean history(Jin10FlashProtocol.Message message) {
        if (message.fullHistory()) records.clear();
        for (JsonNode row : message.data()) apply(row);
        return publish();
    }

    boolean event(JsonNode row) {
        return apply(row) && publish();
    }

    private boolean apply(JsonNode input) {
        if (!(input instanceof ObjectNode row)) return false;
        String id = row.path("id").asText();
        if (!id.matches("[0-9]{1,32}")) return false;
        int action = row.path("action").asInt(1);
        if (action == 3) return records.remove(id) != null;
        if (action != 1 && action != 2) return false;
        ObjectNode previous = records.get(id);
        ObjectNode result = row;
        if (action == 2 && previous != null) {
            result = previous.deepCopy().setAll(row);
            if (previous.get("data") instanceof ObjectNode oldData && row.get("data") instanceof ObjectNode fields) {
                result.set("data", oldData.deepCopy().setAll(fields));
            }
        }
        if (item(result) == null) return records.remove(id) != null;
        records.put(id, result);
        return !result.equals(previous);
    }

    private boolean publish() {
        List<Item> shown = records.values().stream().map(Jin10NewsFeed::item).sorted(NEWEST_FIRST).limit(MAX_ITEMS).toList();
        if (records.size() > MAX_ITEMS) {
            var keep = shown.stream().map(Item::id).collect(java.util.stream.Collectors.toSet());
            records.keySet().retainAll(keep);
        }
        if (latest.ready() && latest.items().equals(shown)) return false;
        latest = new Snapshot(latest.source(), Instant.now(), latest.connected(), true, shown);
        return true;
    }

    private static Item item(ObjectNode row) {
        JsonNode data = row.path("data");
        int type = row.path("type").asInt(-1);
        String time = sourceTime(row.path("time").asText());
        if (type < 0 || type > 2 || time.isBlank() || !data.isObject()) return null;
        String id = row.path("id").asText();
        boolean locked = data.path("lock").asBoolean();
        String title = plainText(data.path("title").asText());
        String content = plainText(data.path(locked ? "vip_desc" : "content").asText());
        if (locked && title.isBlank()) title = plainText(data.path("vip_title").asText());
        if (type == 1) {
            if (title.isBlank()) {
                title = plainText(data.path("country").asText() + data.path("time_period").asText() + data.path("name").asText());
            }
            String unit = plainText(data.path("unit").asText());
            if (!unit.isBlank() && !unit.equals("%") && !title.isBlank()) title += "（" + unit + "）";
            String figures = figures(data);
            if (!figures.isBlank()) content = content.isBlank() ? figures : content + "\n" + figures;
        }
        if (!locked && row.path("remark").isArray()) {
            var paragraphs = new ArrayList<String>();
            if (!content.isBlank()) paragraphs.add(content);
            for (JsonNode remark : row.path("remark")) {
                if (remark.path("lock").asBoolean()) continue;
                String note = plainText(remark.path("content").asText());
                if (!note.isBlank() && !paragraphs.contains(note)) paragraphs.add(note);
            }
            content = String.join("\n\n", paragraphs);
        }
        boolean attachment = data.hasNonNull("pic") || data.hasNonNull("pics")
                || data.hasNonNull("link") || data.hasNonNull("video_url") || !row.path("remark").isEmpty();
        if (title.isBlank() && content.isBlank() && !attachment && !locked) return null;
        if (title.isBlank() && content.isBlank()) title = attachment ? "图文或视频快讯" : "快讯";
        return new Item(id, time, type, row.path("important").asBoolean() || row.path("important").asInt() == 1,
                title, content, "https://flash.jin10.com/detail/" + id);
    }

    private static String figures(JsonNode data) {
        String previous = figure(data, "previous");
        String forecast = figure(data, "consensus");
        String actual = figure(data, "actual");
        String revised = figure(data, "revised");
        if (previous.equals("—") && forecast.equals("—") && actual.equals("—") && revised.equals("—")) return "";
        return "前值 " + previous + "　预期 " + forecast + "　公布 " + actual
                + (revised.equals("—") ? "" : "　前值修正 " + revised);
    }

    private static String figure(JsonNode data, String field) {
        String value = plainText(data.path(field).asText(""));
        if (value.isBlank() || "null".equals(value)) return "—";
        return "%".equals(data.path("unit").asText()) && !value.endsWith("%") ? value + "%" : value;
    }

    private static String sourceTime(String value) {
        if (!value.endsWith("Z")) return value;
        try {
            return SHANGHAI_TIME.format(Instant.parse(value));
        } catch (DateTimeParseException exception) {
            return "";
        }
    }

    private static String plainText(String html) {
        String text = html.replaceAll("(?is)<(script|style)\\b[^>]*>.*?</\\1\\s*>", "")
                .replaceAll("(?i)<br\\b[^>]*>|</(?:p|div|li|h[1-6])\\s*>", "\n")
                .replaceAll("(?is)<!--.*?-->|</?[a-z][a-z0-9:-]*(?:\\s[^<>]*)?\\s*/?>", "");
        return HtmlUtils.htmlUnescape(text).replace('\u00a0', ' ')
                .replaceAll("[\\p{Zs}\\t]+", " ")
                .replaceAll(" *\\R *", "\n").replaceAll("\\n{3,}", "\n\n").strip();
    }
}
