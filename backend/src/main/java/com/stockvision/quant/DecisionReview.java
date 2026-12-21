package com.stockvision.quant;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.dao.DuplicateKeyException;

@Service
public class DecisionReview {
    private final AiGatewayService gateway;
    private final JdbcTemplate jdbc;

    DecisionReview(AiGatewayService gateway, JdbcTemplate jdbc) {
        this.gateway=gateway;
        this.jdbc=jdbc;
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS indicator_review (
              review_key VARCHAR(120) PRIMARY KEY, request_id VARCHAR(40) NOT NULL,
              created_ms BIGINT NOT NULL, status VARCHAR(24) NOT NULL, model VARCHAR(150),
              explanation TEXT, usage_info VARCHAR(500))
            """);
    }

    public void review(String key, ObjectNode facts, ObjectNode item) {
        var previous=jdbc.queryForList("SELECT status,explanation FROM indicator_review WHERE review_key=?",key);
        if(!previous.isEmpty()) {
            item.put("aiState",previous.getFirst().get("status").toString());
            if(previous.getFirst().get("explanation") instanceof String text) item.put("review",text);
            return;
        }
        String requestId=UUID.randomUUID().toString();
        String profile;
        try { profile=gateway.decisionProfile(); }
        catch(RuntimeException ex) { item.put("aiState","OFFLINE"); return; }
        if(profile.isBlank()) { item.put("aiState","UNCONFIGURED"); return; }
        try {
            jdbc.update("INSERT INTO indicator_review(review_key,request_id,created_ms,status) VALUES(?,?,?,'PENDING')",
                    key,requestId,System.currentTimeMillis());
        } catch(DuplicateKeyException e) { return; }
        try {
            var response=gateway.explainDecision(facts,profile,requestId);
            if(response.path("degraded").asBoolean() || !"SUCCEEDED".equals(response.path("status").asText()))
                throw new IllegalStateException("review unavailable");
            String text=response.path("text").asText().strip();
            if(text.isBlank() || text.length()>500 || text.contains("%") || text.contains("％"))
                throw new IllegalArgumentException("invalid review");
            jdbc.update("UPDATE indicator_review SET status='DONE',model=?,explanation=?,usage_info=?,request_id=? WHERE review_key=?",
                    response.path("model").asText(),text,response.path("usage").toString(),response.path("requestId").asText(),key);
            item.put("aiState","DONE").put("review",text);
        } catch(RuntimeException e) {
            jdbc.update("UPDATE indicator_review SET status='UNAVAILABLE' WHERE review_key=?",key);
            item.put("aiState","UNAVAILABLE");
        }
    }
}
