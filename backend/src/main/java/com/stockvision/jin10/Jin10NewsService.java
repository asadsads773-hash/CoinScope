package com.stockvision.jin10;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
final class Jin10NewsService {
    private static final Logger LOG = LoggerFactory.getLogger(Jin10NewsService.class);
    private static final int MAX_PACKET_BYTES = 1024 * 1024;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration FRAME_TIMEOUT = Duration.ofSeconds(25);
    private static final long STREAM_TIMEOUT_MS = Duration.ofMinutes(5).toMillis();
    private static final Set<Integer> GUEST_LOGIN_OK = Set.of(1, 100, 101, 200);

    private final ObjectMapper mapper;
    private final boolean enabled;
    private final QqqNewsShadowStore shadow;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    private final Jin10NewsFeed feed = new Jin10NewsFeed();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("jin10-flash").factory());
    private final Map<SseEmitter, Integer> listeners = new ConcurrentHashMap<>();
    private final Semaphore streamSlots = new Semaphore(48);
    private Connection current;
    private int retry;
    private JsonNode shadowContext;

    @Autowired
    Jin10NewsService(ObjectMapper mapper, @Value("${coinscope.jin10.news.enabled:true}") boolean enabled,
                     QqqNewsShadowStore shadow) {
        this.mapper = mapper;
        this.enabled = enabled;
        this.shadow = shadow;
    }

    Jin10NewsService(ObjectMapper mapper, boolean enabled) {
        this(mapper, enabled, null);
    }

    @PostConstruct
    void start() {
        if (enabled) worker.execute(this::connect);
        worker.scheduleWithFixedDelay(this::heartbeat, 5, 5, TimeUnit.SECONDS);
    }

    @PreDestroy
    void close() {
        dispatch(() -> {
            if (current != null && current.socket != null) current.socket.abort();
            current = null;
            listeners.keySet().forEach(SseEmitter::complete);
        });
        worker.shutdown();
    }

    Jin10NewsFeed.Snapshot news(int limit) {
        return feed.latest().limit(limit);
    }

    SseEmitter stream(int limit) {
        if (!streamSlots.tryAcquire()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "资讯连接数已满，请稍后重试。");
        SseEmitter client = new SseEmitter(STREAM_TIMEOUT_MS);
        listeners.put(client, limit);
        client.onCompletion(() -> remove(client));
        client.onError(error -> remove(client));
        client.onTimeout(() -> remove(client));
        dispatch(() -> send(client, feedEvent(limit).reconnectTime(3000)));
        return client;
    }

    private void remove(SseEmitter client) {
        if (listeners.remove(client) != null) streamSlots.release();
    }

    private SseEmitter.SseEventBuilder feedEvent(int limit) {
        var snapshot = news(limit);
        if (shadowContext == null) return SseEmitter.event().name("feed").data(snapshot);
        ObjectNode event = mapper.valueToTree(snapshot);
        event.set("observation", shadowContext);
        return SseEmitter.event().name("feed").data(event);
    }

    private void send(SseEmitter client, SseEmitter.SseEventBuilder event) {
        try {
            client.send(event);
        } catch (IOException | IllegalStateException exception) {
            remove(client);
        }
    }

    private void publish() {
        listeners.forEach((client, limit) -> send(client, feedEvent(limit)));
    }

    private void heartbeat() {
        Connection connection = current;
        if (connection != null && System.nanoTime() - connection.lastFrame > FRAME_TIMEOUT.toNanos()) {
            disconnect(connection, "upstream heartbeat timed out");
        }
        if (shadow != null) {
            JsonNode latest = shadow.context();
            if (!Objects.equals(shadowContext, latest)) {
                shadowContext = latest;
                publish();
            }
        }
        listeners.keySet().forEach(client -> send(client, SseEmitter.event().comment("ping")));
    }

    private void dispatch(Runnable action) {
        try {
            worker.execute(action);
        } catch (RejectedExecutionException ignored) {
            // A closing application can still receive the last socket callback.
        }
    }

    private void connect() {
        Connection connection = new Connection();
        current = connection;
        http.newWebSocketBuilder().connectTimeout(CONNECT_TIMEOUT).header("Origin", "https://www.jin10.com")
                .buildAsync(URI.create("wss://wss-flash-2.jin10.com/"), connection)
                .whenComplete((socket, error) -> {
                    if (error != null) dispatch(() -> disconnect(connection, error.getClass().getSimpleName()));
                });
    }

    private void disconnect(Connection connection, String reason) {
        if (current != connection) return;
        current = null;
        if (connection.socket != null) connection.socket.abort();
        if (shadow != null && connection.ready) shadow.disconnected(Instant.now());
        if (feed.connected(false)) publish();
        if (worker.isShutdown()) return;
        long delay = Math.min(30L, 1L << Math.min(retry++, 5));
        LOG.info("Jin10 public flash stream disconnected ({}), retry in {} seconds", reason, delay);
        worker.schedule(this::connect, delay, TimeUnit.SECONDS);
    }

    private void receive(Connection connection, byte[] bytes) throws IOException {
        if (connection.key == null) {
            connection.key = Jin10FlashProtocol.sessionKey(bytes);
            connection.socket.sendBinary(ByteBuffer.wrap(Jin10FlashProtocol.guestLogin(connection.key)), true)
                    .exceptionally(error -> {
                        dispatch(() -> disconnect(connection, "guest handshake write failed"));
                        return null;
                    });
            return;
        }
        var message = Jin10FlashProtocol.decode(bytes, connection.key, mapper);
        switch (message.opcode()) {
            case Jin10FlashProtocol.HEARTBEAT -> connection.socket.sendText("", true).exceptionally(error -> {
                dispatch(() -> disconnect(connection, "upstream heartbeat reply failed"));
                return null;
            });
            case Jin10FlashProtocol.LOGIN -> {
                if (!GUEST_LOGIN_OK.contains(message.data().path("status").asInt())) {
                    disconnect(connection, "signed-out flash feed rejected");
                    return;
                }
                connection.ready = true;
                retry = 0;
                if (feed.connected(true)) publish();
            }
            case Jin10FlashProtocol.HISTORY -> {
                if (connection.ready) {
                    if (shadow != null) {
                        var received = Instant.now();
                        message.data().forEach(row -> shadow.acceptNews(row, true, received));
                    }
                    if (feed.history(message)) publish();
                }
            }
            case Jin10FlashProtocol.FLASH, Jin10FlashProtocol.CALENDAR -> {
                if (connection.ready) {
                    if (shadow != null) shadow.acceptNews(message.data(), false, Instant.now());
                    if (feed.event(message.data())) publish();
                }
            }
            default -> { }
        }
    }

    private final class Connection implements WebSocket.Listener {
        private final ByteArrayOutputStream fragments = new ByteArrayOutputStream();
        private WebSocket socket;
        private String key;
        private boolean ready;
        private long lastFrame = System.nanoTime();

        @Override public void onOpen(WebSocket webSocket) {
            dispatch(() -> {
                if (current != this || worker.isShutdown()) {
                    webSocket.abort();
                    return;
                }
                socket = webSocket;
                socket.request(1);
            });
        }

        @Override public java.util.concurrent.CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            if (data.remaining() > MAX_PACKET_BYTES - fragments.size()) {
                dispatch(() -> disconnect(this, "oversized upstream frame"));
                return null;
            }
            byte[] chunk = new byte[data.remaining()];
            data.get(chunk);
            fragments.writeBytes(chunk);
            if (!last) {
                webSocket.request(1);
                return null;
            }
            byte[] frame = fragments.toByteArray();
            fragments.reset();
            dispatch(() -> {
                if (current != this) return;
                try {
                    receive(this, frame);
                    lastFrame = System.nanoTime();
                } catch (IOException | RuntimeException exception) {
                    disconnect(this, "invalid upstream frame");
                }
                if (current == this) webSocket.request(1);
            });
            return null;
        }

        @Override public java.util.concurrent.CompletionStage<?> onClose(WebSocket webSocket, int status, String reason) {
            dispatch(() -> disconnect(this, "upstream closed (" + status + ")"));
            return null;
        }

        @Override public void onError(WebSocket webSocket, Throwable error) {
            dispatch(() -> disconnect(this, error.getClass().getSimpleName()));
        }
    }
}
