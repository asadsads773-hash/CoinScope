package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/system/okx")
public class OkxConnectionsController {
    private static final List<String> FIELDS = List.of("apiKey", "secretKey", "passphrase");
    private final ObjectMapper mapper;
    private final Path file;
    private final Map<String, OkxTradingGateway> gateways;
    private final Map<String, QuantLiveService> execution;
    private final OkxRealAccountService realAccount;
    private final Map<String, OkxTradingGateway.CredentialCheck> checks = new ConcurrentHashMap<>();
    private final Map<String, VerificationFailure> failures = new ConcurrentHashMap<>();
    private ObjectNode saved;

    private record VerificationFailure(Instant attemptedAt, String message) { }

    OkxConnectionsController(ObjectMapper mapper, @Value("${OKX_CREDENTIALS_PATH:}") String path,
            OKXDemoGateway demo, @Qualifier("quantRealGateway") OkxTradingGateway real,
            @Qualifier("quantLiveService") QuantLiveService demoExecution,
            @Qualifier("quantRealLiveService") QuantLiveService realExecution, OkxRealAccountService realAccount) {
        this.mapper = mapper;
        this.file = path.isBlank() ? null : Path.of(path).toAbsolutePath();
        this.gateways = Map.of("demo", demo, "real", real);
        this.execution = Map.of("demo", demoExecution, "real", realExecution);
        this.realAccount = realAccount;
        this.saved = mapper.createObjectNode();
    }

    @PostConstruct
    void load() {
        checks.clear();
        failures.clear();
        if (file == null || Files.notExists(file)) return;
        try (var input = Files.newInputStream(file)) {
            if (!(mapper.readTree(input) instanceof ObjectNode stored) || stored.size() > gateways.size()) {
                throw new IllegalArgumentException();
            }
            stored.fields().forEachRemaining(entry -> {
                if (!gateways.containsKey(entry.getKey())) throw new IllegalArgumentException();
                apply(entry.getKey(), credentials(entry.getValue()));
            });
            saved = stored;
        } catch (IOException | RuntimeException invalid) {
            throw new IllegalStateException("无法加载 OKX 凭证文件。");
        }
    }

    @GetMapping
    public synchronized ResponseEntity<ObjectNode> settings() {
        ObjectNode status = mapper.createObjectNode().put("editable", file != null);
        gateways.forEach((name, gateway) -> {
            ObjectNode item = status.putObject(name).put("configured", gateway.configured());
            OkxTradingGateway.CredentialCheck check = checks.get(name);
            VerificationFailure failure = failures.get(name);
            if (failure != null) {
                item.put("checked", false).put("readable", false).put("tradePermission", false)
                        .put("state", "FAILED")
                        .put("checkedAt", failure.attemptedAt().toEpochMilli())
                        .put("message", "本次核验失败，待核对：" + failure.message());
                if (check == null) item.putNull("lastSuccessAt");
                else item.put("lastSuccessAt", check.checkedAt().toEpochMilli());
                item.putArray("permissions");
            } else if (check == null) {
                item.put("checked", false).put("readable", false).put("tradePermission", false)
                        .put("state", "UNCHECKED")
                        .put("message", "尚未进行只读连接检查。");
                item.putNull("lastSuccessAt");
                item.putArray("permissions");
            } else {
                item.put("checked", true).put("readable", check.readable())
                        .put("tradePermission", check.tradePermission())
                        .put("state", "VERIFIED")
                        .put("accountLevel", check.accountLevel()).put("positionMode", check.positionMode())
                        .put("accountHint", check.accountHint()).put("checkedAt", check.checkedAt().toEpochMilli())
                        .put("lastSuccessAt", check.checkedAt().toEpochMilli())
                        .put("message", "只读连接与权限检查完成。");
                ArrayNode permissions = item.putArray("permissions");
                check.permissions().forEach(permissions::add);
            }
        });
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(status);
    }

    @PutMapping("/{name}")
    public synchronized ResponseEntity<ObjectNode> save(@PathVariable String name, @RequestBody JsonNode payload) {
        if (!gateways.containsKey(name)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未知的 OKX 环境。");
        if (file == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "服务端未配置凭证存储。");
        OkxRestAuthentication replacement = credentials(payload);
        OkxTradingGateway.CredentialCheck[] verified = new OkxTradingGateway.CredentialCheck[1];
        execution.get(name).changeCredentials(() -> {
            verified[0] = gateways.get(name).verifyCredentials(replacement);
            ObjectNode updated = saved.deepCopy();
            updated.set(name, payload);
            persist(updated);
            apply(name, replacement);
            saved = updated;
        });
        checks.put(name, verified[0]);
        failures.remove(name);
        return settings();
    }

    @PostMapping("/{name}/verify")
    public synchronized ResponseEntity<ObjectNode> verify(@PathVariable String name) {
        if (!gateways.containsKey(name)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未知的 OKX 环境。");
        if (!gateways.get(name).configured()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "尚未配置该环境的 OKX API 凭据。");
        }
        try {
            checks.put(name, gateways.get(name).inspectCredentials());
            failures.remove(name);
        } catch (RuntimeException failure) {
            failures.put(name, new VerificationFailure(Instant.now(), failureMessage(failure)));
            throw failure;
        }
        return settings();
    }

    private String failureMessage(RuntimeException failure) {
        if (failure instanceof OkxTradingGateway.TransientReadException
                || failure instanceof com.stockvision.common.TransientReadException) {
            String message = failure.getMessage();
            return redact(message == null || message.isBlank() ? "OKX 读取暂时不可用，等待自动重试。" : message);
        }
        if (failure instanceof ResponseStatusException status
                && status.getReason() != null && !status.getReason().isBlank()) {
            return redact(status.getReason());
        }
        return "OKX 连接或权限检查失败，请重新核对。";
    }

    private String redact(String message) {
        String redacted = message;
        var entries = saved.fields();
        while (entries.hasNext()) {
            JsonNode credentials = entries.next().getValue();
            for (String field : FIELDS) {
                String secret = credentials.path(field).asText("");
                if (secret.length() >= 4) redacted = redacted.replace(secret, "***");
            }
        }
        return redacted;
    }

    private void apply(String name, OkxRestAuthentication replacement) {
        if ("real".equals(name)) realAccount.replaceAuthentication(replacement);
        gateways.get(name).replaceAuthentication(replacement);
    }

    private static OkxRestAuthentication credentials(JsonNode payload) {
        if (payload == null || !payload.isObject() || payload.size() != FIELDS.size() ||
                FIELDS.stream().anyMatch(field -> !payload.path(field).isTextual()
                        || !payload.path(field).asText().matches("[!-~]{1,256}"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请填写完整的 API Key、Secret Key 和 Passphrase。");
        }
        return new OkxRestAuthentication(payload.path("apiKey").asText(), payload.path("secretKey").asText(),
                payload.path("passphrase").asText());
    }

    private void persist(ObjectNode updated) {
        Path temporary = null;
        try {
            Path directory = file.getParent();
            temporary = Files.getFileStore(directory).supportsFileAttributeView("posix")
                    ? Files.createTempFile(directory, ".okx-", ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                    : Files.createTempFile(directory, ".okx-", ".tmp");
            mapper.writeValue(temporary.toFile(), updated);
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException failure) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "凭证保存失败，请检查服务端存储。");
        } finally {
            if (temporary != null) try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
        }
    }
}
