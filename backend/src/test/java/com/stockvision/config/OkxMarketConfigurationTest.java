package com.stockvision.config;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OkxMarketConfigurationTest {
    private final OkxMarketConfiguration configuration = new OkxMarketConfiguration();

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t\n"})
    void leavesTheRequestFactoryUnproxiedWhenNotConfigured(String value) {
        assertThat(OkxMarketConfiguration.parseHttpProxy(value)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1:7898", " HTTP://127.0.0.1:7898 "})
    void parsesAnHttpProxy(String value) {
        Proxy proxy = OkxMarketConfiguration.parseHttpProxy(value);

        assertThat(proxy.type()).isEqualTo(Proxy.Type.HTTP);
        assertThat(proxy.address()).isEqualTo(new InetSocketAddress("127.0.0.1", 7898));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://127.0.0.1:7898", "socks5://127.0.0.1:7898", "127.0.0.1:7898",
            "http://proxy", "http://proxy:0", "http://proxy:-1", "http://proxy:65536",
            "http://proxy:abc", "http://:7898", "http://bad host:7898", "http://proxy:7898/",
            "http://proxy:7898/path", "http://proxy:7898?token=secret", "http://proxy:7898#secret",
            "http://alice:secret@proxy:7898", "http://alice:secret@bad host:7898"
    })
    void rejectsInvalidConfigurationWithoutExposingTheUrlOrCredentials(String value) {
        assertThatThrownBy(() -> OkxMarketConfiguration.parseHttpProxy(value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("OKX_HTTP_PROXY")
                .hasMessageNotContaining(value.trim())
                .hasMessageNotContaining("alice")
                .hasMessageNotContaining("secret")
                .hasNoCause();
    }

    @Test
    void usesTheOriginDirectlyWhenTheProxyIsEmpty() throws Exception {
        try (ServerSocket origin = listen()) {
            CompletableFuture<String> request = receiveHttpRequest(origin);
            RestClient client = client("http://127.0.0.1:" + origin.getLocalPort(), "");

            assertThat(client.get().uri("/api/v5/market/ticker").retrieve().body(String.class)).isEqualTo("ok");
            assertThat(request.get(5, TimeUnit.SECONDS)).isEqualTo("GET /api/v5/market/ticker HTTP/1.1");
        }
    }

    @Test
    void sendsHttpMarketRequestsThroughTheConfiguredProxy() throws Exception {
        try (ServerSocket proxy = listen()) {
            CompletableFuture<String> request = receiveHttpRequest(proxy);
            RestClient client = client("http://market.example.invalid", proxyUrl(proxy));

            assertThat(client.get().uri("/api/v5/market/ticker").retrieve().body(String.class)).isEqualTo("ok");
            assertThat(request.get(5, TimeUnit.SECONDS))
                    .isEqualTo("GET http://market.example.invalid/api/v5/market/ticker HTTP/1.1");
        }
    }

    @Test
    void tunnelsHttpsThroughConnectAndStartsTlsInsideTheTunnel() throws Exception {
        try (ServerSocket proxy = listen()) {
            CompletableFuture<TunnelRequest> request = CompletableFuture.supplyAsync(() -> {
                try (Socket socket = proxy.accept()) {
                    socket.setSoTimeout(5000);
                    String requestLine = readHeaders(socket);
                    socket.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n"
                            .getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                    return new TunnelRequest(requestLine, socket.getInputStream().read());
                } catch (Exception exception) {
                    throw new RuntimeException(exception);
                }
            });
            RestClient client = client("https://market.example.invalid", proxyUrl(proxy));

            assertThatThrownBy(() -> client.get().uri("/api/v5/market/ticker").retrieve().body(String.class))
                    .isInstanceOf(ResourceAccessException.class);
            TunnelRequest tunnel = request.get(5, TimeUnit.SECONDS);
            assertThat(tunnel.requestLine()).isEqualTo("CONNECT market.example.invalid:443 HTTP/1.1");
            assertThat(tunnel.firstTunnelByte()).isEqualTo(0x16); // TLS handshake record, not plaintext HTTP.
        }
    }

    private RestClient client(String baseUrl, String proxy) {
        return configuration.okxRestClient(RestClient.builder(), baseUrl, Duration.ofSeconds(2), proxy);
    }

    private static ServerSocket listen() throws Exception {
        ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        socket.setSoTimeout(5000);
        return socket;
    }

    private static String proxyUrl(ServerSocket proxy) {
        return "http://127.0.0.1:" + proxy.getLocalPort();
    }

    private static CompletableFuture<String> receiveHttpRequest(ServerSocket server) {
        return CompletableFuture.supplyAsync(() -> {
            try (Socket socket = server.accept()) {
                socket.setSoTimeout(5000);
                String requestLine = readHeaders(socket);
                socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                        .getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                return requestLine;
            } catch (Exception exception) {
                throw new RuntimeException(exception);
            }
        });
    }

    private static String readHeaders(Socket socket) throws Exception {
        BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
        String requestLine = reader.readLine();
        String line;
        while ((line = reader.readLine()) != null && !line.isEmpty()) {
            // Consume the headers before replying to the client.
        }
        return requestLine;
    }

    private record TunnelRequest(String requestLine, int firstTunnelByte) {}
}
