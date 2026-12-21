package com.stockvision.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class AutonomousResearchHttpClients implements
        AutonomousResearchPorts.ProposalPort,
        AutonomousResearchPorts.ValidatorPort,
        AutonomousResearchPorts.ContextPort,
        AutonomousResearchPorts.ResearchJobPort {
    private static final Pattern JOB_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,79}");
    private static final Set<String> JOB_STATES = Set.of("QUEUED", "RUNNING", "RETRY_WAIT",
            "SUCCEEDED", "FAILED", "CANCELLED");
    private static final Map<Integer, String> STAGE_VERSIONS = Map.of(
            23, "v12.ai-research.23.1",
            24, "v12.ai-research.24.1",
            25, "v12.ai-research.25.1",
            26, "v12.ai-research.26.1",
            27, "v12.ai-research.27.1");

    private final AutonomousResearchProperties properties;
    private final ObjectMapper mapper;
    private final HttpClient client;

    AutonomousResearchHttpClients(AutonomousResearchProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(properties.getRequestTimeoutMs()))
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public AutonomousResearchPorts.ProposalResponse propose(AutonomousResearchPorts.ProposalRequest request) {
        ObjectNode body = mapper.createObjectNode();
        body.put("schemaVersion", "v12.ai-research.proposal-request.v1");
        body.put("runId", request.runId());
        body.put("callId", request.callId());
        body.put("createdAt", request.createdAt().toString());
        body.put("contextDigest", request.contextDigest());
        body.set("context", request.context());
        ObjectNode constraints = body.putObject("constraints");
        constraints.put("maxCostUsd", request.maxCostUsd());
        constraints.put("responseFormat", "proposal-json-only");
        constraints.put("codeExecution", false);
        constraints.put("tradePermissions", false);
        constraints.put("riskChanges", false);
        var types = constraints.putArray("allowedTaskTypes");
        request.allowedTaskTypes().forEach(types::add);

        JsonNode response = send("POST", configured(properties.getProposalUrl(), "proposal"),
                configured(properties.getProposalToken(), "proposal token"), body);
        if (!"v12.ai-research.proposal-response.v1".equals(response.path("schemaVersion").asText())
                || !response.path("proposal").isObject()) {
            throw new AutonomousResearchPorts.PortProtocolException("proposal response schema is invalid");
        }
        String provider = optionalText(response, "provider", 80);
        String model = optionalText(response, "model", 160);
        BigDecimal cost = optionalNonNegative(response.get("estimatedCostUsd"), "estimatedCostUsd");
        boolean costKnown = response.has("costKnown") ? response.path("costKnown").isBoolean()
                && response.path("costKnown").booleanValue() : cost != null;
        if (!costKnown) cost = null;
        JsonNode usage = sanitizeUsage(response.get("usage"));
        return new AutonomousResearchPorts.ProposalResponse(
                response.path("proposal").deepCopy(), provider, model, cost, usage,
                response.path("gatewayRequestId").asText(null), response.path("gatewayStatus").asText(null),
                response.path("costStatus").asText(null));
    }

    @Override
    public AutonomousResearchPorts.ValidationResponse validate(JsonNode proposal) {
        ObjectNode body = mapper.createObjectNode();
        body.put("schemaVersion", "v12.ai-research.validation-request.v1");
        body.set("proposal", proposal);
        JsonNode response = send("POST", configured(properties.getValidatorUrl(), "validator"),
                configured(properties.getValidatorToken(), "validator token"), body);
        String validationStatus = response.path("status").asText("");
        boolean accepted = response.has("accepted") && response.path("accepted").isBoolean()
                ? response.path("accepted").booleanValue()
                : "accepted".equals(validationStatus);
        if (!"v12.ai-research.validation-result.v1".equals(response.path("schemaVersion").asText())
                || (!Set.of("accepted", "rejected").contains(validationStatus)
                && !response.path("accepted").isBoolean())) {
            throw new AutonomousResearchPorts.PortProtocolException("validation response schema is invalid");
        }
        List<String> issues = stringList(response.get("issues"), 64, 500);
        if (!accepted) {
            return new AutonomousResearchPorts.ValidationResponse(false, null, null,
                    response.path("ruleCheck").isObject() ? response.path("ruleCheck").deepCopy() : null,
                    response.deepCopy(), response.path("instructionCheck").isObject()
                    ? response.path("instructionCheck").deepCopy() : null,
                    issues.isEmpty() ? List.of("proposal rejected by validator") : issues);
        }
        JsonNode normalized = response.get("normalizedProposal");
        String hash = response.path("proposalHash").asText("");
        JsonNode ruleCheck = response.get("ruleCheck");
        JsonNode instructionCheck = response.get("instructionCheck");
        if (normalized == null || !normalized.isObject() || !AutonomousResearchPolicy.validHash(hash)
                || ruleCheck == null || !ruleCheck.isObject() || instructionCheck == null
                || !instructionCheck.isObject() || !"passed".equals(instructionCheck.path("status").asText())
                || !AutonomousResearchPolicy.permissionsAreResearchOnly(response.path("permissions"))) {
            throw new AutonomousResearchPorts.PortProtocolException("accepted validation response is incomplete");
        }
        if (!"passed".equals(ruleCheck.path("status").asText())) {
            throw new AutonomousResearchPorts.PortProtocolException("accepted validation rule check did not pass");
        }
        List<Integer> allowed = new ArrayList<>();
        if (response.path("allowedTaskTypes").isArray()) {
            for (JsonNode value : response.path("allowedTaskTypes")) allowed.add(value.asInt(-1));
        }
        if (!allowed.equals(AutonomousResearchPolicy.TASK_TYPES)) {
            throw new AutonomousResearchPorts.PortProtocolException("validator task allowlist does not match Java policy");
        }
        return new AutonomousResearchPorts.ValidationResponse(true, normalized.deepCopy(), hash,
                ruleCheck.deepCopy(), response.deepCopy(), instructionCheck.deepCopy(), issues);
    }

    @Override
    public AutonomousResearchPorts.ContextResponse read(int limit) {
        URI base = uri(configured(properties.getContextUrl(), "research context"),
                properties.getContextToken());
        String separator = base.toString().contains("?") ? "&" : "?";
        URI target = URI.create(base + separator + "limit=" + Math.max(1, Math.min(limit, 32)));
        JsonNode response = sendUri("GET", target, configured(properties.getContextToken(), "research context token"), null);
        JsonNode sanitized;
        try {
            sanitized = AutonomousResearchPolicy.sanitizeContext(response, mapper);
        } catch (IllegalArgumentException error) {
            throw new AutonomousResearchPorts.PortProtocolException("research context is invalid: " + error.getMessage());
        }
        String digest = AutonomousResearchPolicy.sha256(AutonomousResearchPolicy.canonicalJson(sanitized));
        return new AutonomousResearchPorts.ContextResponse(sanitized, digest);
    }

    @Override
    public AutonomousResearchPorts.JobSnapshot submit(AutonomousResearchPorts.JobSubmission submission) {
        String base = configured(properties.getResearchJobsUrl(), "research jobs");
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        URI target = uri(base + "/internal/v1/jobs", properties.getResearchJobsToken());
        ObjectNode body = mapper.createObjectNode();
        body.put("taskType", "AI_RESEARCH_STAGE");
        body.put("subject", submission.runId());
        body.put("idempotencyKey", submission.idempotencyKey());
        body.put("algorithmVersion", STAGE_VERSIONS.get(submission.taskType()));
        body.put("maxAttempts", 3);
        ObjectNode parameters = body.putObject("parameters");
        parameters.put("item", submission.taskType());
        parameters.put("taskId", submission.taskId());
        parameters.put("runId", submission.runId());
        parameters.put("taskKey", submission.taskKey());
        parameters.put("idempotencyKey", submission.idempotencyKey());
        if (submission.parentExternalJobId() == null) parameters.putNull("parentJobId");
        else parameters.put("parentJobId", submission.parentExternalJobId());
        parameters.put("researchOnly", true);
        body.set("input", AutonomousResearchStageInput.build(submission));
        JsonNode response = sendUri("POST", target,
                configured(properties.getResearchJobsToken(), "research jobs token"), body);
        return parseJob(enrichTerminal(base, response), submission);
    }

    @Override
    public AutonomousResearchPorts.JobSnapshot status(String jobId, String idempotencyKey) {
        if (!JOB_ID.matcher(jobId == null ? "" : jobId).matches()) {
            throw new AutonomousResearchPorts.PortProtocolException("research job id is invalid");
        }
        String base = configured(properties.getResearchJobsUrl(), "research jobs");
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        String encoded = URLEncoder.encode(jobId, StandardCharsets.UTF_8);
        URI target = uri(base + "/internal/v1/jobs/" + encoded, properties.getResearchJobsToken());
        JsonNode response = sendUri("GET", target,
                configured(properties.getResearchJobsToken(), "research jobs token"), null);
        return parseJob(enrichTerminal(base, response), null, idempotencyKey);
    }

    private JsonNode enrichTerminal(String base, JsonNode response) {
        if (response == null || !response.isObject()) return response;
        String state = response.path("status").asText("");
        String jobId = response.path("jobId").asText("");
        if (("FAILED".equals(state) || "CANCELLED".equals(state)) && JOB_ID.matcher(jobId).matches()) {
            ObjectNode combined = ((ObjectNode) response).deepCopy();
            ObjectNode failure = combined.putObject("failure");
            String code = response.path("lastErrorCode").asText("research_job_failed");
            failure.put("code", CODE.matcher(code).matches() ? code : "research_job_failed");
            String message = response.path("lastErrorMessage").asText("研究作业未成功完成。");
            failure.put("message", message.length() > 500 ? message.substring(0, 500) : message);
            failure.put("retryable", false);
            return combined;
        }
        if (!"SUCCEEDED".equals(state) || !JOB_ID.matcher(jobId).matches()) return response;
        String encoded = URLEncoder.encode(jobId, StandardCharsets.UTF_8);
        JsonNode resultResponse = sendUri("GET", uri(
                base + "/internal/v1/jobs/" + encoded + "/result",
                properties.getResearchJobsToken()), properties.getResearchJobsToken(), null);
        ObjectNode combined = ((ObjectNode) response).deepCopy();
        combined.set("result", resultResponse.path("output"));
        return combined;
    }

    private AutonomousResearchPorts.JobSnapshot parseJob(JsonNode response,
                                                         AutonomousResearchPorts.JobSubmission submission) {
        return parseJob(response, submission, submission == null ? null : submission.idempotencyKey());
    }

    private AutonomousResearchPorts.JobSnapshot parseJob(JsonNode response,
                                                         AutonomousResearchPorts.JobSubmission submission,
                                                         String idempotencyKey) {
        if (response == null || !response.isObject()) {
            throw new AutonomousResearchPorts.PortProtocolException("research job response is invalid");
        }
        String jobId = response.path("jobId").asText("");
        String state = response.path("status").asText("");
        if (!JOB_ID.matcher(jobId).matches() || !JOB_STATES.contains(state)) {
            if (response.path("code").isTextual() && response.path("message").isTextual()) {
                String code = response.path("code").asText();
                String message = response.path("message").asText();
                if (!CODE.matcher(code).matches() || message.length() > 500) {
                    throw new AutonomousResearchPorts.PortProtocolException("research job error is invalid");
                }
                return new AutonomousResearchPorts.JobSnapshot("", "failed", null,
                        code, message, "UPSTREAM_MISSING".equals(code));
            }
            throw new AutonomousResearchPorts.PortProtocolException("research job response identity is invalid");
        }
        String normalized = state.toLowerCase(java.util.Locale.ROOT);
        if ("queued".equals(normalized) || "retry_wait".equals(normalized)) normalized = "queued";
        String failureCode = null;
        String failureMessage = null;
        boolean retryable = false;
        JsonNode failure = response.get("failure");
        if (failure != null && !failure.isNull()) {
            if (!failure.isObject()) throw new AutonomousResearchPorts.PortProtocolException("research job failure is invalid");
            failureCode = failure.path("code").asText("");
            failureMessage = failure.path("message").asText("");
            if (!failureCode.isEmpty() && !CODE.matcher(failureCode).matches()) {
                throw new AutonomousResearchPorts.PortProtocolException("research failure code is invalid");
            }
            if (failureMessage.length() > 500) {
                throw new AutonomousResearchPorts.PortProtocolException("research failure message is too long");
            }
            if (failure.has("retryable")) {
                if (!failure.path("retryable").isBoolean()) {
                    throw new AutonomousResearchPorts.PortProtocolException("research retryable flag is invalid");
                }
                retryable = failure.path("retryable").booleanValue();
            }
        }
        JsonNode result = response.get("result");
        if ("succeeded".equals(normalized)) {
            if (result == null) throw new AutonomousResearchPorts.PortProtocolException("succeeded research job has no result");
            try {
                result = AutonomousResearchPolicy.sanitizeJobResult(result, mapper);
            } catch (IllegalArgumentException error) {
                throw new AutonomousResearchPorts.PortProtocolException("research result is invalid: " + error.getMessage());
            }
        } else {
            result = null;
        }
        return new AutonomousResearchPorts.JobSnapshot(jobId, normalized, result, failureCode, failureMessage, retryable);
    }

    private JsonNode send(String method, String url, String token, JsonNode body) {
        return sendUri(method, uri(url, token), token, body);
    }

    private JsonNode sendUri(String method, URI uri, String token, JsonNode body) {
        byte[] payload = null;
        if (body != null) {
            try {
                payload = mapper.writeValueAsBytes(body);
            } catch (IOException error) {
                throw new AutonomousResearchPorts.PortProtocolException("cannot encode research request", error);
            }
            if (payload.length > Math.max(properties.getMaxResponseBytes(), 262_144)) {
                throw new AutonomousResearchPorts.PortProtocolException("research request exceeds size limit");
            }
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(properties.getRequestTimeoutMs()))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + token);
        String internalToken = properties.getResearchJobsToken();
        if (internalToken != null && !internalToken.isBlank()) {
            builder.header("X-Research-Service-Token", internalToken);
        }
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofByteArray(payload));
        }
        HttpResponse<java.io.InputStream> response;
        try {
            response = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException error) {
            throw new AutonomousResearchPorts.PortUnavailableException("research upstream is unavailable", error);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AutonomousResearchPorts.PortUnavailableException("research upstream request was interrupted", error);
        }
        try (var stream = response.body()) {
            byte[] raw = stream.readNBytes(properties.getMaxResponseBytes() + 1);
            if (raw.length > properties.getMaxResponseBytes()) {
                throw new AutonomousResearchPorts.PortProtocolException("research upstream response is too large");
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new AutonomousResearchPorts.PortUnavailableException(
                        "research upstream returned HTTP " + response.statusCode());
            }
            JsonNode parsed = mapper.readTree(raw);
            if (parsed == null) {
                throw new AutonomousResearchPorts.PortProtocolException("research upstream returned an empty response");
            }
            return parsed;
        } catch (IOException error) {
            throw new AutonomousResearchPorts.PortProtocolException("research upstream returned invalid JSON", error);
        }
    }

    private URI uri(String url, String token) {
        if (token == null || token.isBlank()) {
            throw new AutonomousResearchPorts.PortUnavailableException("research upstream identity is not configured");
        }
        try {
            URI uri = URI.create(url);
            if (!Set.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null
                    || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
                throw new IllegalArgumentException("invalid upstream URL");
            }
            return uri;
        } catch (RuntimeException error) {
            throw new AutonomousResearchPorts.PortUnavailableException("research upstream URL is invalid", error);
        }
    }

    private static String configured(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new AutonomousResearchPorts.PortUnavailableException(label + " is not configured");
        }
        return value;
    }

    private static String optionalText(JsonNode node, String field, int maximum) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual() || value.textValue().length() > maximum) {
            throw new AutonomousResearchPorts.PortProtocolException("proposal response " + field + " is invalid");
        }
        return value.textValue();
    }

    private static BigDecimal optionalNonNegative(JsonNode value, String field) {
        if (value == null || value.isNull()) return null;
        if (!value.isNumber() || !Double.isFinite(value.asDouble()) || value.asDouble() < 0) {
            throw new AutonomousResearchPorts.PortProtocolException(field + " is invalid");
        }
        return value.decimalValue();
    }

    private JsonNode sanitizeUsage(JsonNode usage) {
        if (usage == null || usage.isNull()) return null;
        if (!usage.isObject()) throw new AutonomousResearchPorts.PortProtocolException("usage is invalid");
        ObjectNode safe = mapper.createObjectNode();
        Iterator<String> names = usage.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            if (!Set.of("inputTokens", "outputTokens", "totalTokens", "cachedTokens",
                    "reasoningTokens", "requests").contains(name)) {
                throw new AutonomousResearchPorts.PortProtocolException("unknown usage field");
            }
            JsonNode value = usage.get(name);
            if (!value.isIntegralNumber() || value.asLong() < 0 || value.asLong() > 1_000_000_000_000L) {
                throw new AutonomousResearchPorts.PortProtocolException("usage value is invalid");
            }
            safe.put(name, value.longValue());
        }
        return safe;
    }

    private static List<String> stringList(JsonNode value, int maximumItems, int maximumLength) {
        if (value == null || value.isNull()) return List.of();
        if (!value.isArray() || value.size() > maximumItems) {
            throw new AutonomousResearchPorts.PortProtocolException("issues list is invalid");
        }
        List<String> items = new ArrayList<>();
        for (JsonNode item : value) {
            if (!item.isTextual() || item.textValue().length() > maximumLength) {
                throw new AutonomousResearchPorts.PortProtocolException("issue text is invalid");
            }
            items.add(item.textValue());
        }
        return List.copyOf(items);
    }
}
