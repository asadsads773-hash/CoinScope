package com.stockvision.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ClickHouseCandleClientTest {
    private final ConcurrentLinkedQueue<String> requests = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Response> responses = new ConcurrentLinkedQueue<>();
    private HttpServer server;
    private ClickHouseCandleClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.add(exchange.getRequestURI().getRawQuery() + "\n"
                        + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                Response response = responses.poll();
                if (response == null) response = new Response(500, "unexpected request");
                byte[] body = response.body().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(response.status(), body.length == 0 ? -1 : body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        client = new ClickHouseCandleClient(new ObjectMapper(), "http://127.0.0.1:" + server.getAddress().getPort(), "archive", "test", "");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void purgeScopesMutationAndVerifiesAllRevisionsWithoutFinal() {
        responses.addAll(List.of(new Response(200, "2\n"), new Response(200, ""), new Response(200, "0\n")));

        client.deleteInstrument(19L, 37L);

        assertThat(requests).hasSize(3);
        String preCheck = requests.remove();
        assertThat(preCheck).contains("session_id=coinscope-candle-archive-archive", "wait_end_of_query=1",
                "apply_mutations_on_fly=0", "SELECT count() FROM market_candle_history WHERE instrument_id=19");
        assertThat(requests.remove()).contains("session_id=coinscope-candle-archive-archive", "mutations_sync=2",
                "ALTER TABLE market_candle_history DELETE WHERE instrument_id=19 AND version<=37");
        assertThat(requests.remove()).isEqualTo(preCheck);
    }

    @Test
    void noRowsDoesNotSubmitMutation() {
        responses.add(new Response(200, "0\n"));

        client.deleteInstrument(19L, 37L);

        assertThat(requests).singleElement().asString().contains("SELECT count()");
    }

    @Test
    void mutationFailureIsNotMaskedEvenForHttp200() {
        responses.addAll(List.of(new Response(200, "2\n"), new Response(200, "Code: 42. DB::Exception: Failed")));

        assertThatThrownBy(() -> client.deleteInstrument(19L, 37L))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("unexpected response body");
        assertThat(requests).hasSize(2);
    }

    @Test
    void abortsRatherThanAssumingCompletionWhenRowsRemain() {
        responses.addAll(List.of(new Response(200, "2\n"), new Response(200, ""), new Response(200, "1\n")));

        assertThatThrownBy(() -> client.deleteInstrument(19L, 37L))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("purge verification failed");
    }

    @Test
    void archiveInsertIsSynchronousAndSharesPurgeSession() {
        responses.add(new Response(200, ""));

        client.insert(List.of());

        assertThat(requests).singleElement().asString().contains("session_id=coinscope-candle-archive-archive",
                "async_insert=0", "wait_end_of_query=1", "INSERT INTO market_candle_history");
    }

    @Test
    void confirmedCoverageReadsOnlyTimestampsFromFinalState() throws Exception {
        responses.add(new Response(200, "{\"open_time\":180000}\n{\"open_time\":240000}\n"));

        assertThat(client.confirmedTimes(19L, 7, 120_000L, 360_000L)).containsExactlyInAnyOrder(180_000L, 240_000L);
        assertThat(requests).singleElement().asString().contains("SELECT DISTINCT open_time",
                "FROM market_candle_history FINAL", "state=2", "open_time>=120000", "open_time<360000",
                "FORMAT JSONEachRow");
    }

    private record Response(int status, String body) { }
}
