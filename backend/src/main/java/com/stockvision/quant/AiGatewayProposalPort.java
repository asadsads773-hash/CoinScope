package com.stockvision.quant;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;

final class AiGatewayProposalPort implements AutonomousResearchPorts.ProposalPort {
    private static final String QUESTION =
            "你是量化研究提案生成器。只返回一个 JSON 对象，不要 Markdown、解释或代码。"
                    + "严格使用 v12.round3.proposal.v1：包含 schemaVersion、proposalId、createdAt、source{type=ai,model}、"
                    + "title、hypothesis、mechanism、symbols、timeframe、direction、factor{name,inputs,formula,lookbackBars}、"
                    + "rules{entry,exit,risk{stopAtr,maxHoldBars}}、invalidation、expectedEffect。"
                    + "factor.name 和 factor.inputs 必须是小写字母下划线标识符。formula 只能是算术表达式，"
                    + "禁止赋值、三元表达式、方括号索引和自然语言。可用示例是 close / lag(close, 20) - 1。"
                    + "rules.entry 和 rules.exit 必须使用 {factor:<factor.name>,op:<gt|gte|lt|lte|eq|neq>,value:<number>}，"
                    + "或使用 all、any、not 组合。invalidation 必须是至少一个字符串的数组。"
                    + "只能研究白名单标的和周期，不得请求代码执行、交易、订单、实盘、权限、风控修改或外部地址。"
                    + "引用输入中的数据缺失时保持保守，不得编造已执行结果。";

    private final AiGatewayService gateway;
    private final ObjectMapper mapper;

    AiGatewayProposalPort(AiGatewayService gateway, ObjectMapper mapper) {
        this.gateway = gateway;
        this.mapper = mapper;
    }

    @Override
    public AutonomousResearchPorts.ProposalResponse propose(AutonomousResearchPorts.ProposalRequest request) {
        String profileId;
        try {
            JsonNode settings = gateway.settings();
            profileId = settings.path("defaultProfileId").asText("");
        } catch (AiGatewayException error) {
            throw gatewayFailure(error);
        } catch (RuntimeException error) {
            throw new AutonomousResearchPorts.PortUnavailableException("AI service settings are unavailable", error);
        }
        if (profileId.isBlank()) {
            throw new AutonomousResearchPorts.PortUnavailableException("AI default profile is not configured");
        }
        ObjectNode context = mapper.createObjectNode();
        ObjectNode modules = context.putObject("modules");
        modules.set("researchContext", request.context());
        ObjectNode policy = modules.putObject("proposalPolicy");
        policy.put("schemaVersion", "v12.round3.proposal.v1");
        ArrayNode symbols = policy.putArray("allowedSymbols");
        symbols.add("BTC").add("XAU").add("QQQ").add("SPY");
        ArrayNode timeframes = policy.putArray("allowedTimeframes");
        timeframes.add("15m").add("1H").add("4H").add("1D").add("1W");
        ArrayNode directions = policy.putArray("allowedDirections");
        directions.add("long").add("short").add("both");
        ArrayNode taskTypes = policy.putArray("allowedTaskTypes");
        AutonomousResearchPolicy.TASK_TYPES.forEach(taskTypes::add);
        policy.put("codeExecution", false);
        policy.put("tradePermissions", false);
        policy.put("riskChanges", false);
        policy.put("maxCostUsd", request.maxCostUsd());

        JsonNode response;
        try {
            response = gateway.autonomousProposal(profileId, QUESTION, context.toString(),
                    1200, "v12-ai-proposal-" + request.runId());
        } catch (AiGatewayException error) {
            throw gatewayFailure(error);
        } catch (RuntimeException error) {
            throw new AutonomousResearchPorts.PortUnavailableException("AI gateway call failed", error);
        }
        String text = response.path("text").asText("");
        if (text.isBlank() || text.length() > 65_536) {
            throw new AutonomousResearchPorts.PortProtocolException("AI proposal text is empty or too large");
        }
        JsonNode proposal;
        try {
            proposal = mapper.readTree(text);
        } catch (JsonProcessingException error) {
            throw new AutonomousResearchPorts.PortProtocolException("AI proposal is not valid JSON", error);
        }
        if (proposal == null || !proposal.isObject()) {
            throw new AutonomousResearchPorts.PortProtocolException("AI proposal must be a JSON object");
        }
        String model = response.path("model").asText("");
        if (model.isBlank()) model = proposal.path("source").path("model").asText("");
        String status = response.path("status").asText("");
        if (!status.isBlank() && !"SUCCEEDED".equals(status)
                && !"CACHE_HIT".equals(status) && !"DEGRADED_CACHE".equals(status)) {
            throw new AutonomousResearchPorts.PortProtocolException("AI gateway returned a non-success call status");
        }
        JsonNode costNode = response.path("cost").get("amountUsd");
        BigDecimal cost = null;
        if (costNode != null && !costNode.isNull()) {
            if (!costNode.isNumber() || !Double.isFinite(costNode.asDouble()) || costNode.asDouble() < 0) {
                throw new AutonomousResearchPorts.PortProtocolException("AI gateway returned an invalid cost");
            }
            cost = costNode.decimalValue();
        }
        return new AutonomousResearchPorts.ProposalResponse(proposal.deepCopy(), "ai-gateway",
                model.isBlank() ? null : model, cost,
                response.path("usage").isObject() ? response.path("usage").deepCopy() : null,
                response.path("requestId").asText(null),
                status.isBlank() ? null : status,
                response.path("cost").path("status").asText(null));
    }

    private static RuntimeException gatewayFailure(AiGatewayException error) {
        String code = error.code() == null ? "" : error.code();
        if ("PAID_BUDGET_DISABLED".equals(code) || code.contains("BUDGET")
                || "BUDGET_REJECTED".equals(error.callStatus()) || error.status().value() == 429) {
            return new AutonomousResearchPorts.PortBudgetException("AI gateway budget rejected the proposal call", error);
        }
        return new AutonomousResearchPorts.PortUnavailableException(
                "AI gateway call failed: " + (code.isBlank() ? "unknown" : code), error);
    }
}
