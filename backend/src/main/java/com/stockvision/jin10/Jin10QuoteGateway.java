package com.stockvision.jin10;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 交易侠 7201 行情网关客户端。
 *
 * <p>协议要点：连接后先发 u16(912)+u32(3063)，服务端回 4 字节小端 uint32，把它当作十进制字符串密钥，
 * 之后所有帧逐字节 XOR；再发 21100 登录，成功（code=1）后订阅 10003 高级报价，
 * 服务端以 10005（含开高低收/买卖价/昨收）与 10021（短报价）推送，3 秒一轮。
 *
 * <p>网关登录需要 gatewayKey：优先用配置的静态密钥，否则通过游客注册/登录自动换取；
 * 两者都不可用时保持重试并把原因暴露在 {@link #status()} 中。
 */
public class Jin10QuoteGateway implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(Jin10QuoteGateway.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DATETIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MSG_HANDSHAKE_TYPE = 912;
    private static final int MSG_HANDSHAKE_BUILD = 3063;
    private static final int MSG_LOGIN = 21100;
    private static final int MSG_HEARTBEAT = 1210;
    private static final int MSG_SUBSCRIBE_ADVANCED = 10003;
    private static final int MSG_ADVANCED_QUOTE = 10005;
    private static final int MSG_SHORT_QUOTE = 10021;
    private static final int SUBSCRIBE_PROTOCOL = 3000;
    private static final int MAX_CODES = 200;

    public enum State {
        DISABLED, CONNECTING, AUTHENTICATING, CONNECTED, RECONNECTING
    }

    public record Status(boolean enabled, State state, boolean authenticated, String keySource,
            String endpoint, String lastError, String lastQuoteAt, int quoteCount) {
    }

    private final Jin10Properties properties;
    private final Jin10GuestAuth guestAuth;
    private final HttpClient http;
    private final ScheduledExecutorService executor;
    private final ConcurrentHashMap<String, Jin10Quote> quotes = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean authenticating = new AtomicBoolean();
    private final AtomicBoolean connecting = new AtomicBoolean();
    private final AtomicLong lastQuoteAt = new AtomicLong();
    private final AtomicLong lastFrameAt = new AtomicLong();

    private volatile State state = State.DISABLED;
    private volatile String lastError;
    private volatile String endpoint;
    private volatile String keySource;
    private volatile WebSocket socket;
    private volatile String connectionKey;
    private volatile boolean authenticated;
    private volatile String gatewayKey = "";
    private volatile long guestId;
    private volatile long userId;
    private volatile String hardwareId = "";
    private int endpointIndex;
    private int reconnectAttempt;

    public Jin10QuoteGateway(Jin10Properties properties, Jin10GuestAuth guestAuth, HttpClient http) {
        this.properties = properties;
        this.guestAuth = guestAuth;
        this.http = http;
        this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "jin10-quote-gateway");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** 启动采集：配置了静态密钥就直接连网关，否则先换游客凭据。 */
    public void start() {
        if (!properties.isEnabled()) {
            state = State.DISABLED;
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }
        hardwareId = properties.getGateway().getHardwareId();
        if (hardwareId == null || hardwareId.isBlank()) {
            hardwareId = java.util.UUID.randomUUID().toString();
        }
        String configuredKey = properties.getGateway().getKey();
        if (configuredKey != null && !configuredKey.isBlank()) {
            gatewayKey = configuredKey.trim();
            guestId = properties.getGateway().getGuestId();
            userId = properties.getGateway().getUserId();
            keySource = "config";
            scheduleConnect(Duration.ZERO);
        } else {
            scheduleCredentialRefresh(Duration.ZERO);
        }
        Duration heartbeat = properties.getHeartbeatInterval();
        executor.scheduleWithFixedDelay(this::heartbeat, heartbeat.toMillis(), heartbeat.toMillis(),
                TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
        running.set(false);
        closeSocket();
        state = properties.isEnabled() ? State.RECONNECTING : State.DISABLED;
        executor.shutdownNow();
    }

    public Status status() {
        long lastAt = lastQuoteAt.get();
        return new Status(properties.isEnabled(), state, authenticated, keySource, endpoint, lastError,
                lastAt == 0 ? null : Instant.ofEpochMilli(lastAt).toString(), quotes.size());
    }

    public List<Jin10Quote> quoteList() {
        return quotes.values().stream()
                .sorted(Comparator.comparing(Jin10Quote::code))
                .toList();
    }

    public Jin10Quote quote(String code) {
        return code == null ? null : quotes.get(code);
    }

    public boolean isFresh() {
        long lastAt = lastQuoteAt.get();
        return lastAt > 0 && System.currentTimeMillis() - lastAt <= properties.getQuoteStaleAfter().toMillis();
    }

    private void scheduleConnect(Duration delay) {
        if (!running.get()) {
            return;
        }
        executor.schedule(this::connect, Math.max(0, delay.toMillis()), TimeUnit.MILLISECONDS);
    }

    private void connect() {
        if (!running.get() || socket != null || !connecting.compareAndSet(false, true)) {
            return;
        }
        List<String> endpoints = endpoints();
        if (endpoints.isEmpty()) {
            connecting.set(false);
            lastError = "No Jin10 gateway endpoint configured";
            state = State.RECONNECTING;
            return;
        }
        String target = endpoints.get(Math.floorMod(endpointIndex++, endpoints.size()));
        endpoint = target;
        state = State.CONNECTING;
        try {
            http.newWebSocketBuilder()
                    .connectTimeout(properties.getGateway().getConnectTimeout())
                    .buildAsync(URI.create(target), new Listener())
                    .whenComplete((webSocket, error) -> {
                        connecting.set(false);
                        if (error != null) {
                            fail("Gateway connect failed: " + rootMessage(error));
                        }
                    });
        } catch (RuntimeException exception) {
            connecting.set(false);
            fail("Gateway connect failed: " + exception.getMessage());
        }
    }

    private void fail(String reason) {
        lastError = reason;
        authenticated = false;
        connectionKey = null;
        closeSocket();
        state = State.RECONNECTING;
        scheduleReconnect();
    }

    private void scheduleReconnect() {
        if (!running.get()) {
            return;
        }
        long delay = Math.min(1000L << Math.min(reconnectAttempt++, 5),
                properties.getGateway().getMaxReconnectDelay().toMillis());
        scheduleConnect(Duration.ofMillis(delay));
    }

    private void scheduleCredentialRefresh(Duration delay) {
        if (!running.get() || !authenticating.compareAndSet(false, true)) {
            return;
        }
        executor.schedule(() -> {
            try {
                Jin10Session session = guestAuth.bootstrap();
                gatewayKey = session.gatewayKey();
                guestId = session.guestId();
                userId = session.userId();
                hardwareId = session.hardwareId();
                keySource = "guest";
                lastError = null;
                authenticating.set(false);
                scheduleConnect(Duration.ZERO);
            } catch (RuntimeException exception) {
                authenticating.set(false);
                lastError = "Guest credential failed: " + exception.getMessage();
                state = State.RECONNECTING;
                log.warn("Jin10 guest credential unavailable: {}", exception.getMessage());
                scheduleReconnect();
            }
        }, Math.max(0, delay.toMillis()), TimeUnit.MILLISECONDS);
    }

    private List<String> endpoints() {
        Set<String> values = new LinkedHashSet<>();
        String primary = properties.getGateway().getUrl();
        if (secureEndpoint(primary)) {
            values.add(primary.trim());
        }
        for (String fallback : properties.getGateway().getFallbackUrls()) {
            if (secureEndpoint(fallback)) {
                values.add(fallback.trim());
            }
        }
        return new ArrayList<>(values);
    }

    private static boolean secureEndpoint(String endpoint) {
        return endpoint != null && endpoint.regionMatches(true, 0, "wss://", 0, 6);
    }

    private void closeSocket() {
        WebSocket current = socket;
        socket = null;
        connectionKey = null;
        if (current != null) {
            try {
                current.abort();
            } catch (RuntimeException exception) {
                // 关闭旧连接失败不影响后续重连。
            }
        }
    }

    private void send(WebSocket webSocket, byte[] frame) {
        String key = connectionKey;
        byte[] payload = key == null ? frame : Jin10Binary.xor(frame, key);
        webSocket.sendBinary(ByteBuffer.wrap(payload), true).exceptionally(error -> {
            log.debug("Jin10 gateway send failed: {}", error.getMessage());
            return null;
        });
    }

    private void heartbeat() {
        WebSocket current = socket;
        if (!running.get() || current == null) {
            return;
        }
        long idleMs = System.currentTimeMillis() - lastFrameAt.get();
        if (authenticated && idleMs > properties.getQuoteStaleAfter().toMillis() * 2) {
            fail("Gateway idle for " + idleMs + "ms");
            return;
        }
        send(current, new Jin10Binary.Writer().u16(MSG_HEARTBEAT).toByteArray());
    }

    private void handleFrame(WebSocket webSocket, byte[] frame) {
        lastFrameAt.set(System.currentTimeMillis());
        if (connectionKey == null) {
            if (frame.length < 4) {
                return;
            }
            connectionKey = Jin10Binary.keyOf(frame);
            sendLogin(webSocket);
            return;
        }
        byte[] plain = Jin10Binary.xor(frame, connectionKey);
        Jin10Binary.Reader reader = new Jin10Binary.Reader(plain);
        if (reader.remaining() < 2) {
            return;
        }
        int type = reader.u16();
        switch (type) {
            case MSG_HEARTBEAT -> send(webSocket, new Jin10Binary.Writer().u16(MSG_HEARTBEAT).toByteArray());
            case MSG_LOGIN -> handleLoginResult(reader);
            case MSG_ADVANCED_QUOTE -> handleAdvancedQuote(reader);
            case MSG_SHORT_QUOTE -> handleShortQuote(reader);
            default -> {
                // 1200/1000/10003 等辅助帧不参与报价展示。
            }
        }
    }

    private void sendLogin(WebSocket webSocket) {
        state = State.AUTHENTICATING;
        byte[] login = new Jin10Binary.Writer()
                .u16(MSG_LOGIN)
                .string(gatewayKey)
                .i8(properties.getGateway().getPlatformType())
                .string("")
                .string(hardwareId)
                .u32(properties.getGateway().getAppVersion())
                .u32(1L + java.util.concurrent.ThreadLocalRandom.current().nextInt(100_000))
                .i64(122)
                .u32(userId)
                .u32(guestId)
                .u8(2)
                .u8(0)
                .toByteArray();
        send(webSocket, login);
    }

    private void handleLoginResult(Jin10Binary.Reader reader) {
        int code = reader.remaining() >= 2 ? reader.i16() : -1;
        if (code == 1) {
            authenticated = true;
            reconnectAttempt = 0;
            lastError = null;
            state = State.CONNECTED;
            log.info("Jin10 quote gateway authenticated ({} key)", keySource);
            sendSubscribe();
            return;
        }
        authenticated = false;
        lastError = "Quote gateway rejected credentials: code " + code;
        log.warn("Jin10 quote gateway rejected credentials: code {}", code);
        gatewayKey = "";
        keySource = null;
        closeSocket();
        state = State.RECONNECTING;
        if (properties.getAuth().isRegisterEnabled()) {
            scheduleCredentialRefresh(Duration.ofSeconds(1));
        } else {
            scheduleReconnect();
        }
    }

    private void sendSubscribe() {
        WebSocket current = socket;
        if (current == null) {
            return;
        }
        List<String> codes = subscribeCodes();
        if (codes.isEmpty()) {
            return;
        }
        Jin10Binary.Writer writer = new Jin10Binary.Writer()
                .u16(MSG_SUBSCRIBE_ADVANCED)
                .u32(SUBSCRIBE_PROTOCOL)
                .u16(codes.size());
        codes.forEach(writer::string);
        send(current, writer.toByteArray());
        log.info("Jin10 quote subscribed to {} instruments", codes.size());
    }

    private List<String> subscribeCodes() {
        Set<String> codes = new LinkedHashSet<>();
        for (String raw : properties.getInstruments()) {
            if (raw == null) {
                continue;
            }
            String code = raw.trim();
            if (code.isEmpty() || code.length() > 32 || codes.size() >= MAX_CODES) {
                continue;
            }
            codes.add(code);
        }
        return new ArrayList<>(codes);
    }

    private void handleAdvancedQuote(Jin10Binary.Reader reader) {
        Jin10Quote quote = readAdvancedQuote(reader);
        if (quote != null) {
            quotes.put(quote.code(), quote);
            lastQuoteAt.set(System.currentTimeMillis());
        }
    }

    private void handleShortQuote(Jin10Binary.Reader reader) {
        Jin10Quote quote = readShortQuote(reader, quotes);
        if (quote != null) {
            quotes.put(quote.code(), quote);
            lastQuoteAt.set(System.currentTimeMillis());
        }
    }

    /** 解析 10005 高级报价：代码 + 8 个 i64/1e6 价格 + 成交金额 + u32 秒级时间戳。 */
    static Jin10Quote readAdvancedQuote(Jin10Binary.Reader reader) {
        try {
            String code = reader.string();
            BigDecimal last = price(reader.i64());
            BigDecimal bid = price(reader.i64());
            BigDecimal ask = price(reader.i64());
            long volume = reader.i64();
            BigDecimal high = price(reader.i64());
            BigDecimal open = price(reader.i64());
            BigDecimal low = price(reader.i64());
            BigDecimal prevClose = price(reader.i64());
            if (reader.remaining() >= 8) {
                reader.i64();
            }
            long ts = reader.remaining() >= 4 ? reader.u32() : 0;
            return buildQuote(code, ts, last, bid, ask, open, high, low, prevClose, volume);
        } catch (RuntimeException exception) {
            log.debug("Jin10 advanced quote parse failed: {}", exception.getMessage());
            return null;
        }
    }

    /** 解析 10021 短报价：代码 + 时间戳 + 现价 + 昨收，其余字段沿用已有报价。 */
    static Jin10Quote readShortQuote(Jin10Binary.Reader reader, Map<String, Jin10Quote> existingQuotes) {
        try {
            String code = reader.string();
            long ts = reader.u32();
            BigDecimal last = price(reader.i64());
            BigDecimal prevClose = price(reader.i64());
            Jin10Quote existing = existingQuotes.get(code);
            BigDecimal bid = existing == null ? last : existing.bid();
            BigDecimal ask = existing == null ? last : existing.ask();
            BigDecimal open = existing == null ? prevClose : existing.open();
            BigDecimal high = existing == null ? last : existing.high();
            BigDecimal low = existing == null ? last : existing.low();
            long volume = existing == null ? 0 : existing.volume();
            return buildQuote(code, ts, last, bid, ask, open, high, low, prevClose, volume);
        } catch (RuntimeException exception) {
            log.debug("Jin10 short quote parse failed: {}", exception.getMessage());
            return null;
        }
    }

    private static Jin10Quote buildQuote(String code, long ts, BigDecimal last, BigDecimal bid, BigDecimal ask,
            BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal prevClose, long volume) {
        BigDecimal change = last.subtract(prevClose);
        BigDecimal percent = prevClose.signum() == 0 ? BigDecimal.ZERO
                : change.multiply(BigDecimal.valueOf(100)).divide(prevClose, 4, RoundingMode.HALF_UP);
        String datetime = ts > 0 ? Instant.ofEpochSecond(ts).atZone(ZONE).format(DATETIME) : null;
        return new Jin10Quote(code, datetime, ts, last, bid, ask, open, high, low, prevClose, change, percent,
                volume);
    }

    private static BigDecimal price(long raw) {
        return BigDecimal.valueOf(raw, 6);
    }

    private static String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }

    private final class Listener implements WebSocket.Listener {
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(256);

        @Override
        public void onOpen(WebSocket webSocket) {
            socket = webSocket;
            connectionKey = null;
            buffer.reset();
            lastFrameAt.set(System.currentTimeMillis());
            send(webSocket, new Jin10Binary.Writer()
                    .u16(MSG_HANDSHAKE_TYPE)
                    .u32(MSG_HANDSHAKE_BUILD)
                    .toByteArray());
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            byte[] chunk = new byte[data.remaining()];
            data.get(chunk);
            buffer.write(chunk, 0, chunk.length);
            if (last) {
                byte[] frame = buffer.toByteArray();
                buffer.reset();
                try {
                    handleFrame(webSocket, frame);
                } catch (RuntimeException exception) {
                    log.debug("Jin10 gateway frame error: {}", exception.getMessage());
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            if (socket == webSocket) {
                authenticated = false;
                socket = null;
                connectionKey = null;
                if (running.get()) {
                    state = State.RECONNECTING;
                    lastError = "Gateway closed: " + statusCode + (reason == null || reason.isBlank() ? "" : " " + reason);
                    scheduleReconnect();
                }
            }
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            if (socket == webSocket) {
                fail("Gateway error: " + rootMessage(error));
            }
        }
    }
}
