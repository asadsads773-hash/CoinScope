package com.stockvision.quant;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class OkxConnectionsControllerTest {
    @Test
    void savesOnlyAfterVerificationAndReturnsStatusWithoutCredentials(@TempDir Path directory) throws Exception {
        var mapper = new ObjectMapper();
        var demo = mock(OKXDemoGateway.class);
        var real = mock(OkxTradingGateway.class);
        var demoExecution = mock(QuantLiveService.class);
        var realExecution = mock(QuantLiveService.class);
        var account = mock(OkxRealAccountService.class);
        doAnswer(call -> {
            call.getArgument(0, Runnable.class).run();
            return null;
        }).when(demoExecution).changeCredentials(any());
        var path = directory.resolve("connections.json");
        var controller = new OkxConnectionsController(mapper, path.toString(), demo, real, demoExecution, realExecution, account);
        var candidate = mapper.createObjectNode().put("apiKey", "test-key")
                .put("secretKey", "test-secret").put("passphrase", "test-passphrase");
        doThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY)).doReturn(
                new OkxTradingGateway.CredentialCheck(true, List.of("read_only", "trade"), true,
                        "2", "net_mode", "****-key", Instant.parse("2026-12-18T04:00:00Z")))
                .when(demo).verifyCredentials(any());
        assertThrows(ResponseStatusException.class, () -> controller.save("demo", candidate));
        assertFalse(Files.exists(path));
        verify(demo, never()).replaceAuthentication(any());
        var checked = new OkxTradingGateway.CredentialCheck(true, List.of("read_only", "trade"), true,
                "2", "net_mode", "****-key", Instant.parse("2026-12-18T04:00:00Z"));
        when(demo.configured()).thenReturn(true);
        var response = controller.save("demo", candidate);
        assertEquals("no-store", response.getHeaders().getCacheControl());
        assertTrue(response.getBody().path("editable").asBoolean());
        assertTrue(response.getBody().path("demo").path("configured").asBoolean());
        assertTrue(response.getBody().path("demo").path("checked").asBoolean());
        assertTrue(response.getBody().path("demo").path("readable").asBoolean());
        assertEquals("VERIFIED", response.getBody().path("demo").path("state").asText());
        assertEquals(Instant.parse("2026-12-18T04:00:00Z").toEpochMilli(),
                response.getBody().path("demo").path("lastSuccessAt").asLong());
        assertTrue(response.getBody().path("demo").path("tradePermission").asBoolean());
        assertEquals("****-key", response.getBody().path("demo").path("accountHint").asText());
        assertEquals("read_only", response.getBody().path("demo").path("permissions").get(0).asText());
        assertFalse(response.getBody().toString().contains("test-key"));
        assertFalse(response.getBody().toString().contains("test-secret"));
        assertFalse(response.getBody().toString().contains("test-passphrase"));
        assertFalse(response.getBody().path("real").path("checked").asBoolean());
        assertEquals(candidate, mapper.readTree(path.toFile()).get("demo"));
        verifyNoInteractions(account);
        var restored = new OkxConnectionsController(mapper, path.toString(), demo, real, demoExecution, realExecution, account);
        restored.load();
        verify(demo, times(2)).replaceAuthentication(any());
        assertFalse(restored.settings().getBody().path("demo").path("checked").asBoolean(),
                "A restart must require a fresh read-only connection check");
        assertEquals("UNCHECKED", restored.settings().getBody().path("demo").path("state").asText());
    }

    @Test void verifiesStoredCredentialsWithoutReturningOrChangingSecrets(@TempDir Path directory) {
        var mapper = new ObjectMapper();
        var demo = mock(OKXDemoGateway.class);
        var real = mock(OkxTradingGateway.class);
        var demoExecution = mock(QuantLiveService.class);
        var realExecution = mock(QuantLiveService.class);
        var account = mock(OkxRealAccountService.class);
        when(demo.configured()).thenReturn(true);
        var checked = new OkxTradingGateway.CredentialCheck(true, List.of("read_only"), false,
                "2", "long_short_mode", "****1234", Instant.parse("2026-12-18T04:01:00Z"));
        when(demo.inspectCredentials()).thenReturn(checked);
        var controller = new OkxConnectionsController(mapper, directory.resolve("connections.json").toString(),
                demo, real, demoExecution, realExecution, account);
        var response = controller.verify("demo");
        assertEquals("no-store", response.getHeaders().getCacheControl());
        assertTrue(response.getBody().path("demo").path("readable").asBoolean());
        assertEquals("VERIFIED", response.getBody().path("demo").path("state").asText());
        assertEquals(Instant.parse("2026-12-18T04:01:00Z").toEpochMilli(),
                response.getBody().path("demo").path("lastSuccessAt").asLong());
        assertFalse(response.getBody().path("demo").path("tradePermission").asBoolean());
        assertEquals("2026-12-18T04:01:00Z", checked.checkedAt().toString());
        assertEquals("read_only", response.getBody().path("demo").path("permissions").get(0).asText());
        assertEquals("****1234", response.getBody().path("demo").path("accountHint").asText());
        verify(demo).inspectCredentials();
        verify(real).configured();
        verifyNoMoreInteractions(real);
        verifyNoInteractions(demoExecution, realExecution, account);
    }

    @Test
    void successThenFailureKeepsLastSuccessButNeverReportsReadable(@TempDir Path directory) {
        var mapper = new ObjectMapper();
        var demo = mock(OKXDemoGateway.class);
        var real = mock(OkxTradingGateway.class);
        var demoExecution = mock(QuantLiveService.class);
        var realExecution = mock(QuantLiveService.class);
        var account = mock(OkxRealAccountService.class);
        when(demo.configured()).thenReturn(true);
        var first = new OkxTradingGateway.CredentialCheck(true, List.of("read_only"), false,
                "2", "net_mode", "****-first", Instant.parse("2026-12-19T05:00:00Z"));
        when(demo.inspectCredentials()).thenReturn(first)
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "OKX 网络读取暂时失败，等待自动重试。"));
        var controller = new OkxConnectionsController(mapper, directory.resolve("connections.json").toString(),
                demo, real, demoExecution, realExecution, account);

        var success = controller.verify("demo").getBody();
        assertEquals("VERIFIED", success.path("demo").path("state").asText());
        assertEquals(first.checkedAt().toEpochMilli(), success.path("demo").path("lastSuccessAt").asLong());
        assertEquals("UNCHECKED", success.path("real").path("state").asText());

        assertThrows(ResponseStatusException.class, () -> controller.verify("demo"));
        var failed = controller.settings().getBody();
        var item = failed.path("demo");
        assertEquals("FAILED", item.path("state").asText());
        assertFalse(item.path("checked").asBoolean());
        assertFalse(item.path("readable").asBoolean());
        assertEquals(0, item.path("permissions").size());
        assertFalse(item.path("tradePermission").asBoolean());
        assertEquals(first.checkedAt().toEpochMilli(), item.path("lastSuccessAt").asLong());
        assertTrue(item.path("checkedAt").asLong() >= first.checkedAt().toEpochMilli());
        assertTrue(item.path("message").asText().contains("待核对"));
        assertEquals("UNCHECKED", failed.path("real").path("state").asText());
        assertFalse(failed.path("real").path("checked").asBoolean());
        assertFalse(failed.toString().contains("synthetic-secret"));
    }

    @Test
    void retryAfterFailureRestoresVerificationAndRefreshesPermissions(@TempDir Path directory) {
        var mapper = new ObjectMapper();
        var demo = mock(OKXDemoGateway.class);
        var real = mock(OkxTradingGateway.class);
        var demoExecution = mock(QuantLiveService.class);
        var realExecution = mock(QuantLiveService.class);
        var account = mock(OkxRealAccountService.class);
        when(demo.configured()).thenReturn(true);
        var first = new OkxTradingGateway.CredentialCheck(true, List.of("read_only"), false,
                "2", "net_mode", "****-first", Instant.parse("2026-12-19T05:00:00Z"));
        var second = new OkxTradingGateway.CredentialCheck(true, List.of("read_only", "trade"), true,
                "2", "long_short_mode", "****-second", Instant.parse("2026-12-19T05:02:00Z"));
        when(demo.inspectCredentials()).thenReturn(first)
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "本次读取失败。"))
                .thenReturn(second);
        var controller = new OkxConnectionsController(mapper, directory.resolve("connections.json").toString(),
                demo, real, demoExecution, realExecution, account);

        controller.verify("demo");
        assertThrows(ResponseStatusException.class, () -> controller.verify("demo"));
        var restored = controller.verify("demo").getBody();
        assertEquals("VERIFIED", restored.path("demo").path("state").asText());
        assertTrue(restored.path("demo").path("readable").asBoolean());
        assertTrue(restored.path("demo").path("tradePermission").asBoolean());
        assertEquals(List.of("read_only", "trade"),
                mapper.convertValue(restored.path("demo").path("permissions"), List.class));
        assertEquals(second.checkedAt().toEpochMilli(), restored.path("demo").path("lastSuccessAt").asLong());
        assertEquals("****-second", restored.path("demo").path("accountHint").asText());
    }

    @Test
    void saveFailureDoesNotReplacePreviousVerifiedState(@TempDir Path directory) {
        var mapper = new ObjectMapper();
        var demo = mock(OKXDemoGateway.class);
        var real = mock(OkxTradingGateway.class);
        var demoExecution = mock(QuantLiveService.class);
        var realExecution = mock(QuantLiveService.class);
        var account = mock(OkxRealAccountService.class);
        doAnswer(call -> {
            call.getArgument(0, Runnable.class).run();
            return null;
        }).when(demoExecution).changeCredentials(any());
        when(demo.configured()).thenReturn(true);
        var previous = new OkxTradingGateway.CredentialCheck(true, List.of("read_only"), false,
                "2", "net_mode", "****-previous", Instant.parse("2026-12-19T05:03:00Z"));
        when(demo.inspectCredentials()).thenReturn(previous);
        when(demo.verifyCredentials(any()))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "新凭证认证失败。"));
        var path = directory.resolve("connections.json");
        var controller = new OkxConnectionsController(mapper, path.toString(), demo, real, demoExecution, realExecution, account);

        controller.verify("demo");
        var candidate = mapper.createObjectNode().put("apiKey", "synthetic-new-key")
                .put("secretKey", "synthetic-new-secret").put("passphrase", "synthetic-new-passphrase");
        assertThrows(ResponseStatusException.class, () -> controller.save("demo", candidate));

        var retained = controller.settings().getBody();
        assertEquals("VERIFIED", retained.path("demo").path("state").asText());
        assertTrue(retained.path("demo").path("readable").asBoolean());
        assertEquals("****-previous", retained.path("demo").path("accountHint").asText());
        assertEquals(previous.checkedAt().toEpochMilli(), retained.path("demo").path("lastSuccessAt").asLong());
        assertFalse(Files.exists(path));
        verify(demo, never()).replaceAuthentication(any());
        assertFalse(retained.toString().contains("synthetic-new"));
    }

    @Test
    void timeoutFailureIsRecordedAsPendingAndDoesNotExposeSecrets(@TempDir Path directory) throws Exception {
        var mapper = new ObjectMapper();
        var demo = mock(OKXDemoGateway.class);
        var real = mock(OkxTradingGateway.class);
        var demoExecution = mock(QuantLiveService.class);
        var realExecution = mock(QuantLiveService.class);
        var account = mock(OkxRealAccountService.class);
        when(demo.configured()).thenReturn(true);
        var path = directory.resolve("connections.json");
        var stored = mapper.createObjectNode().set("demo", mapper.createObjectNode()
                .put("apiKey", "synthetic-timeout-key").put("secretKey", "synthetic-timeout-secret")
                .put("passphrase", "synthetic-timeout-passphrase"));
        Files.writeString(path, mapper.writeValueAsString(stored));
        when(demo.inspectCredentials()).thenThrow(
                new OkxTradingGateway.TransientReadException("OKX 网络读取暂时失败，等待自动重试。"));
        var controller = new OkxConnectionsController(mapper, path.toString(), demo, real, demoExecution, realExecution, account);
        controller.load();

        assertThrows(OkxTradingGateway.TransientReadException.class, () -> controller.verify("demo"));
        var body = controller.settings().getBody();
        assertEquals("FAILED", body.path("demo").path("state").asText());
        assertFalse(body.path("demo").path("checked").asBoolean());
        assertFalse(body.path("demo").path("readable").asBoolean());
        assertTrue(body.path("demo").path("message").asText().contains("网络读取暂时失败"));
        assertTrue(body.path("demo").path("lastSuccessAt").isNull());
        String json = body.toString();
        assertFalse(json.contains("synthetic-timeout-key"));
        assertFalse(json.contains("synthetic-timeout-secret"));
        assertFalse(json.contains("synthetic-timeout-passphrase"));
    }
}
