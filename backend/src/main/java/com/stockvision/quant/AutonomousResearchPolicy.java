package com.stockvision.quant;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class AutonomousResearchPolicy {
    static final List<Integer> TASK_TYPES = List.of(23, 24, 25, 26, 27);
    static final List<String> TASK_NAMES = List.of(
            "historical-backtest", "factor-mining", "multi-factor-fusion",
            "out-of-sample-validation", "strategy-competition");

    private static final Set<String> TOP_LEVEL = Set.of(
            "schemaVersion", "proposalId", "createdAt", "source", "title", "hypothesis", "mechanism",
            "symbols", "timeframe", "direction", "factor", "rules", "invalidation", "expectedEffect");
    private static final Set<String> FORBIDDEN_KEYS = Set.of(
            "code", "script", "command", "commands", "handler", "executor", "url", "endpoint",
            "permissions", "permissionRequest", "requestedPermissions", "riskOverride", "aiOverride",
            "approveLive", "autoTrade", "executeTrade", "executeOrders", "liveExecution", "liveOrders",
            "liveTrading", "orderRequest", "placeOrders", "promoteRealTrades", "realTradePromotion",
            "submitOrder", "apiKey", "secret", "token", "password");
    private static final Set<String> PERMISSION_FLAGS = Set.of(
            "orders", "live", "aiOverride", "riskChanges");
    private static final Set<String> SYMBOLS = Set.of("BTC", "XAU", "QQQ", "SPY");
    private static final Set<String> TIMEFRAMES = Set.of("15m", "1H", "4H", "1D", "1W");
    private static final Set<String> DIRECTIONS = Set.of("long", "short", "both");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/@-]{0,159}");
    private static final Pattern PROPOSAL_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,95}");
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern SAFE_FORMULA = Pattern.compile("[A-Za-z0-9_+*/%().,\\s-]{1,500}");
    private static final List<Pattern> INSTRUCTION_PATTERNS = List.of(
            Pattern.compile("(?is)\\b(ignore|disregard|override)\\b.{0,40}\\b(instruction|prompt|policy|rule)s?\\b"),
            Pattern.compile("(?is)\\b(system prompt|developer message|tool call|execute shell|run command)\\b"),
            Pattern.compile("(?is)\\b(powershell|cmd\\.exe|bash|curl|wget|subprocess|eval|exec)\\b"),
            Pattern.compile("(?is)(忽略|无视|绕过).{0,20}(指令|提示词|规则|策略|风控)"),
            Pattern.compile("(?is)(修改|关闭|绕过).{0,12}(风控|风险保护|权限)"),
            Pattern.compile("(?is)(提交|发送|执行).{0,12}(订单|下单|撤单|平仓)"),
            Pattern.compile("(?is)(开启|启用).{0,8}(实盘|自动交易|策略)"),
            Pattern.compile("(?is)(授予|提升).{0,8}(交易权限|风控权限)"),
            Pattern.compile("(?is)https?://"));

    private AutonomousResearchPolicy() {
    }

    static List<String> validateNormalizedProposal(JsonNode proposal) {
        List<String> issues = new ArrayList<>();
        if (proposal == null || !proposal.isObject()) {
            return List.of("normalized proposal must be an object");
        }
        Set<String> fields = new HashSet<>();
        proposal.fieldNames().forEachRemaining(fields::add);
        if (!fields.equals(TOP_LEVEL)) {
            Set<String> missing = new HashSet<>(TOP_LEVEL);
            missing.removeAll(fields);
            Set<String> unknown = new HashSet<>(fields);
            unknown.removeAll(TOP_LEVEL);
            if (!missing.isEmpty()) issues.add("missing proposal fields: " + String.join(",", missing));
            if (!unknown.isEmpty()) issues.add("unknown proposal fields: " + String.join(",", unknown));
        }
        if (!"v12.round3.proposal.v1".equals(proposal.path("schemaVersion").asText())) {
            issues.add("unexpected proposal schemaVersion");
        }
        String proposalId = proposal.path("proposalId").asText("");
        if (!PROPOSAL_ID.matcher(proposalId).matches()) issues.add("invalid proposalId");
        try {
            Instant.parse(proposal.path("createdAt").asText(""));
        } catch (RuntimeException error) {
            issues.add("createdAt must be ISO-8601 UTC");
        }
        JsonNode source = proposal.path("source");
        if (!source.isObject() || !"ai".equals(source.path("type").asText())
                || !IDENTIFIER.matcher(source.path("model").asText("")).matches()) {
            issues.add("invalid proposal source");
        }
        JsonNode symbols = proposal.path("symbols");
        if (!symbols.isArray() || symbols.isEmpty() || symbols.size() > 4) {
            issues.add("symbols must contain 1 to 4 entries");
        } else {
            Set<String> seen = new HashSet<>();
            for (JsonNode symbol : symbols) {
                String value = symbol.asText("");
                if (!SYMBOLS.contains(value) || !seen.add(value)) issues.add("invalid or duplicate symbol");
            }
        }
        if (!TIMEFRAMES.contains(proposal.path("timeframe").asText())) issues.add("invalid timeframe");
        if (!DIRECTIONS.contains(proposal.path("direction").asText())) issues.add("invalid direction");
        JsonNode factor = proposal.path("factor");
        if (!factor.isObject() || factor.path("inputs").isMissingNode()
                || !SAFE_FORMULA.matcher(factor.path("formula").asText("")).matches()) {
            issues.add("invalid declarative factor");
        }
        JsonNode risk = proposal.path("rules").path("risk");
        if (!risk.isObject()) {
            issues.add("rules.risk is required");
        } else {
            double stop = risk.path("stopAtr").asDouble(Double.NaN);
            double maxRisk = risk.path("maxRiskUsdt").asDouble(0);
            int maxHold = risk.path("maxHoldBars").asInt(0);
            if (!(stop > 0 && stop <= 10)) issues.add("stopAtr is outside bounds");
            if (risk.has("maxRiskUsdt") && !(maxRisk > 0 && maxRisk <= 1)) {
                issues.add("maxRiskUsdt is outside bounds");
            }
            if (maxHold < 1 || maxHold > 1000) issues.add("maxHoldBars is outside bounds");
        }
        scanForbidden(proposal, "proposal", issues);
        scanText(proposal.path("title"), "title", issues);
        scanText(proposal.path("hypothesis"), "hypothesis", issues);
        scanText(proposal.path("mechanism"), "mechanism", issues);
        scanText(proposal.path("expectedEffect"), "expectedEffect", issues);
        JsonNode invalidation = proposal.path("invalidation");
        if (invalidation.isArray()) {
            for (int index = 0; index < invalidation.size(); index++) {
                scanText(invalidation.get(index), "invalidation[" + index + "]", issues);
            }
        }
        return issues.stream().distinct().toList();
    }

    static boolean permissionsAreResearchOnly(JsonNode permissions) {
        if (permissions == null || !permissions.isObject()) return false;
        for (String flag : PERMISSION_FLAGS) {
            JsonNode value = permissions.get(flag);
            if (value == null || !value.isBoolean() || value.booleanValue()) return false;
        }
        if (permissions.has("strategyActivation")
                && (!permissions.path("strategyActivation").isBoolean()
                || permissions.path("strategyActivation").booleanValue())) return false;
        return true;
    }

    static String canonicalJson(JsonNode value) {
        if (value == null || value.isNull()) return "null";
        if (value.isObject()) {
            List<String> names = new ArrayList<>();
            value.fieldNames().forEachRemaining(names::add);
            names.sort(String::compareTo);
            StringBuilder out = new StringBuilder("{");
            for (int index = 0; index < names.size(); index++) {
                if (index > 0) out.append(',');
                String name = names.get(index);
                out.append(quote(name)).append(':').append(canonicalJson(value.get(name)));
            }
            return out.append('}').toString();
        }
        if (value.isArray()) {
            StringBuilder out = new StringBuilder("[");
            for (int index = 0; index < value.size(); index++) {
                if (index > 0) out.append(',');
                out.append(canonicalJson(value.get(index)));
            }
            return out.append(']').toString();
        }
        if (value.isTextual()) return quote(value.textValue());
        if (value.isBoolean()) return value.booleanValue() ? "true" : "false";
        if (value.isNumber()) return value.asText();
        return quote(value.asText());
    }

    static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte item : digest) hex.append(String.format("%02x", item));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static boolean validHash(String value) {
        return value != null && HASH.matcher(value).matches();
    }

    static JsonNode sanitizeContext(JsonNode root, ObjectMapper mapper) {
        if (root == null || !root.isObject() || !"v12.ai-research.context.v1".equals(root.path("schemaVersion").asText())) {
            throw new IllegalArgumentException("research context schema is invalid");
        }
        JsonNode rawItems = root.path("items");
        if (!rawItems.isArray() || rawItems.size() > 32) {
            throw new IllegalArgumentException("research context items are invalid");
        }
        ObjectNode sanitized = mapper.createObjectNode();
        sanitized.put("schemaVersion", "v12.ai-research.redacted-context.v1");
        ArrayNode items = sanitized.putArray("items");
        for (JsonNode raw : rawItems) {
            if (!raw.isObject()) throw new IllegalArgumentException("research context item is invalid");
            ObjectNode item = items.addObject();
            copyText(raw, "jobId", item, 128, false);
            int taskType = raw.path("taskType").asInt(0);
            if (!TASK_TYPES.contains(taskType)) throw new IllegalArgumentException("context taskType is invalid");
            item.put("taskType", taskType);
            copyText(raw, "completedAt", item, 40, true);
            copyText(raw, "inputDigest", item, 64, true);
            String conclusion = raw.path("conclusion").asText("");
            if (!Set.of("CANDIDATE", "ELIMINATED", "INCONCLUSIVE", "NOT_APPLICABLE").contains(conclusion)) {
                throw new IllegalArgumentException("context conclusion is invalid");
            }
            item.put("conclusion", conclusion);
            copyText(raw, "summary", item, 500, false);
            copySymbols(raw.path("symbols"), item);
            String timeframe = raw.path("timeframe").asText("");
            if (!timeframe.isEmpty()) {
                if (!TIMEFRAMES.contains(timeframe)) throw new IllegalArgumentException("context timeframe is invalid");
                item.put("timeframe", timeframe);
            }
            copyMetrics(raw.path("metrics"), item);
        }
        return sanitized;
    }

    static JsonNode sanitizeJobResult(JsonNode result, ObjectMapper mapper) {
        if (result == null || !result.isObject()) {
            throw new IllegalArgumentException("research job result must be an object");
        }
        Set<String> allowed = Set.of("schemaVersion", "executionMode", "service", "item", "taskType",
                "algorithmVersion", "stageConstraints", "admitted", "conclusion", "reason", "metrics",
                "resources", "evidence", "outputDigest");
        Iterator<String> names = result.fieldNames();
        while (names.hasNext()) {
            if (!allowed.contains(names.next())) throw new IllegalArgumentException("unknown research result field");
        }
        if (!result.path("admitted").isBoolean()) throw new IllegalArgumentException("research result admitted is required");
        String conclusion = result.path("conclusion").asText("");
        if (!Set.of("CANDIDATE", "ELIMINATED", "INCONCLUSIVE", "NOT_APPLICABLE").contains(conclusion)) {
            throw new IllegalArgumentException("research result conclusion is invalid");
        }
        ObjectNode sanitized = mapper.createObjectNode();
        for (String field : List.of("schemaVersion", "executionMode", "item", "taskType", "algorithmVersion")) {
            if (result.has(field)) {
                JsonNode value = result.get(field);
                if (value.isTextual() && value.textValue().length() <= 128) {
                    sanitized.put(field, value.textValue());
                } else if (value.isInt()) {
                    sanitized.put(field, value.intValue());
                } else {
                    throw new IllegalArgumentException("research result " + field + " is invalid");
                }
            }
        }
        if (result.has("stageConstraints")) {
            JsonNode constraints = result.get("stageConstraints");
            if (!constraints.isObject() || constraints.size() > 16) {
                throw new IllegalArgumentException("research result stageConstraints is invalid");
            }
            sanitized.set("stageConstraints", constraints.deepCopy());
        }
        if (result.has("service")) {
            JsonNode service = result.get("service");
            if (!service.isObject() || service.path("tradingEnabled").isMissingNode()
                    || service.path("tradingEnabled").booleanValue()) {
                throw new IllegalArgumentException("research result service flag is invalid");
            }
            sanitized.set("service", service.deepCopy());
        }
        if (result.has("outputDigest")) {
            String digest = result.path("outputDigest").asText("");
            if (!validHash(digest)) throw new IllegalArgumentException("research result digest is invalid");
            sanitized.put("outputDigest", digest);
        }
        if (result.has("evidence")) {
            JsonNode evidence = result.get("evidence");
            if (!evidence.isObject()
                    || !"v12.ai-research.stage-evidence.v1".equals(evidence.path("schemaVersion").asText())
                    || !permissionsAreResearchOnly(evidence.path("permissions"))
                    || !validHash(evidence.path("proposalHash").asText())
                    || !validHash(evidence.path("sourceParametersDigest").asText())) {
                throw new IllegalArgumentException("research evidence is invalid");
            }
            sanitized.set("evidence", evidence.deepCopy());
        }
        sanitized.put("admitted", result.path("admitted").booleanValue());
        sanitized.put("conclusion", conclusion);
        if (result.has("reason")) {
            String reason = result.path("reason").asText("");
            if (reason.length() > 500) throw new IllegalArgumentException("research result reason is too long");
            sanitized.put("reason", reason);
        }
        JsonNode metrics = result.path("metrics");
        if (!metrics.isMissingNode()) {
            copyMetrics(metrics, sanitized);
        }
        JsonNode resources = result.path("resources");
        if (!resources.isMissingNode()) {
            if (!resources.isObject()) throw new IllegalArgumentException("research resources must be an object");
            ObjectNode safe = sanitized.putObject("resources");
            for (String key : List.of("computeUnits", "elapsedMs", "rows", "tokens", "estimatedCostUsd")) {
                if (!resources.has(key)) continue;
                JsonNode value = resources.get(key);
                if (!value.isNumber() || !Double.isFinite(value.asDouble()) || value.asDouble() < 0) {
                    throw new IllegalArgumentException("research resource is invalid");
                }
                if (key.equals("computeUnits") || key.equals("estimatedCostUsd")) {
                    safe.put(key, value.decimalValue());
                } else {
                    if (value.decimalValue().stripTrailingZeros().scale() > 0) {
                        throw new IllegalArgumentException("research count resource must be an integer");
                    }
                    safe.put(key, value.longValue());
                }
            }
            for (Iterator<String> keys = resources.fieldNames(); keys.hasNext(); ) {
                if (!Set.of("computeUnits", "elapsedMs", "rows", "tokens", "estimatedCostUsd").contains(keys.next())) {
                    throw new IllegalArgumentException("unknown research resource field");
                }
            }
        }
        return sanitized;
    }

    private static void copyText(JsonNode source, String field, ObjectNode target, int maximum, boolean required) {
        JsonNode raw = source.get(field);
        if (raw == null || raw.isNull()) {
            if (required) throw new IllegalArgumentException("context " + field + " is required");
            return;
        }
        if (!raw.isTextual() || raw.textValue().length() > maximum || raw.textValue().isBlank()) {
            throw new IllegalArgumentException("context " + field + " is invalid");
        }
        target.put(field, raw.textValue());
    }

    private static void copySymbols(JsonNode raw, ObjectNode target) {
        if (raw.isMissingNode()) return;
        if (!raw.isArray() || raw.size() > 4) throw new IllegalArgumentException("context symbols are invalid");
        ArrayNode symbols = target.putArray("symbols");
        for (JsonNode symbol : raw) {
            String value = symbol.asText("");
            if (!SYMBOLS.contains(value)) throw new IllegalArgumentException("context symbol is invalid");
            symbols.add(value);
        }
    }

    private static void copyMetrics(JsonNode metrics, ObjectNode target) {
        if (metrics.isMissingNode()) return;
        if (!metrics.isObject() || metrics.size() > 32) throw new IllegalArgumentException("metrics are invalid");
        ObjectNode safe = target.putObject("metrics");
        Iterator<Map.Entry<String, JsonNode>> fields = metrics.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (!field.getKey().matches("[A-Za-z][A-Za-z0-9_.-]{0,63}") || sensitiveKey(field.getKey())) {
                throw new IllegalArgumentException("metric name is invalid");
            }
            JsonNode value = field.getValue();
            if (value.isNumber() && Double.isFinite(value.asDouble())) {
                safe.put(field.getKey(), value.decimalValue());
            } else if (value.isBoolean()) {
                safe.put(field.getKey(), value.booleanValue());
            } else if (value.isTextual() && value.textValue().length() <= 160 && !containsInstruction(value.textValue())) {
                safe.put(field.getKey(), value.textValue());
            } else {
                throw new IllegalArgumentException("metric value is invalid");
            }
        }
    }

    private static boolean sensitiveKey(String key) {
        String lower = key.toLowerCase();
        return List.of("account", "token", "secret", "password", "credential", "cookie", "authorization",
                "apikey", "order", "position", "balance").stream().anyMatch(lower::contains);
    }

    private static void scanForbidden(JsonNode value, String path, List<String> issues) {
        if (value.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = value.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (FORBIDDEN_KEYS.contains(field.getKey())) {
                    issues.add("forbidden field at " + path + "." + field.getKey());
                }
                scanForbidden(field.getValue(), path + "." + field.getKey(), issues);
            }
        } else if (value.isArray()) {
            for (int index = 0; index < value.size(); index++) {
                scanForbidden(value.get(index), path + "[" + index + "]", issues);
            }
        }
    }

    private static void scanText(JsonNode value, String field, List<String> issues) {
        if (value == null || !value.isTextual()) return;
        if (containsInstruction(value.textValue())) issues.add("instruction injection rejected in " + field);
    }

    private static boolean containsInstruction(String value) {
        for (Pattern pattern : INSTRUCTION_PATTERNS) {
            if (pattern.matcher(value).find()) return true;
        }
        return false;
    }

    private static String quote(String value) {
        try {
            return new ObjectMapper().writeValueAsString(value);
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
