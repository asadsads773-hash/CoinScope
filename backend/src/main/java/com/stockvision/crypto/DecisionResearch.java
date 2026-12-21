package com.stockvision.crypto;

import static com.stockvision.crypto.DecisionEngine.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockvision.quant.QuantServiceClient;
import com.stockvision.research.ResearchJobService;
import com.stockvision.research.ResearchPrincipal;
import com.stockvision.research.ResearchProperties;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
class DecisionResearch {
    private final ResearchJobService jobs;
    private final ResearchProperties config;
    private final QuantServiceClient quant;
    private final ObjectMapper mapper;
    private final JdbcTemplate db;
    private final boolean oosEnabled;

    DecisionResearch(ResearchJobService jobs, ResearchProperties config, QuantServiceClient quant,
                     ObjectMapper mapper, JdbcTemplate db,
                     @Value("${coinscope.out-of-sample.enabled:false}") boolean oosEnabled) {
        this.jobs=jobs; this.config=config; this.quant=quant; this.mapper=mapper; this.db=db;
        this.oosEnabled=oosEnabled;
    }

    // Only the system-owned task for this exact market and completed 4H interval may contribute.
    ObjectNode evidence(String id,long at,List<Bar> bars) {
        ObjectNode evidence=mapper.createObjectNode();
        long boundary=at/(16*STEP)*(16*STEP);
        try {
            if(config.isJobsEnabled() && config.configured()) {
                var task=jobs.triggerScheduledAt(id,Instant.ofEpochMilli(boundary),Instant.now());
                JsonNode job=task.job();
                evidence.put("marketJob",task.action());
                if(job!=null) {
                    job=jobs.detail(ResearchPrincipal.scheduler(),job.path("jobId").asText());
                    evidence.put("marketJob",job.path("status").asText());
                    JsonNode result=job.path("result");
                    JsonNode market=result.path("output").isObject()?result.path("output").path("marketState"):result.path("marketState");
                    if("SUCCEEDED".equals(job.path("status").asText()) && id.equals(market.path("market").asText())
                            && "4H".equals(market.path("timeframe").asText())
                            && market.path("effectiveSamples").path("closedCandles").asInt()>=300
                            && Instant.parse(market.path("cutoff").asText()).toEpochMilli()==boundary) {
                        String regime=market.path("state").asText();
                        if(Set.of("trend","range").contains(regime)) evidence.put("regime",regime);
                    }
                }
            }
        } catch(RuntimeException e) { evidence.put("marketJob","UNAVAILABLE"); }
        try {
            var input=mapper.createObjectNode().put("bar","15m").put("bars",600).put("horizon",3).put("closedThrough",at);
            var closes=input.putArray("series").addObject().put("instId",id).putArray("closes");
            for(Bar b:bars.subList(bars.size()-600,bars.size())) closes.add(b.c());
            JsonNode scan=quant.factorScan(input);
            JsonNode result=scan.path("results").path(0);
            if(id.equals(result.path("instId").asText())) {
                var metrics=evidence.putObject("factors");
                for(JsonNode f:result.path("factors")) {
                    String factor=f.path("id").asText();
                    double value=f.path("latestPercentile").asDouble(-1);
                    if(Set.of("momentum","volatility","deviation").contains(factor) && value>=0 && value<=1)
                        metrics.put(factor,value);
                }
            }
        } catch(RuntimeException e) { evidence.put("factorStatus","UNAVAILABLE"); }
        evidence.set("pipeline", pipeline(id, at));
        return evidence;
    }

    private ObjectNode pipeline(String id, long at) {
        ObjectNode result = mapper.createObjectNode();
        result.set("outOfSample", module("out-of-sample", oosEnabled,
                count("SELECT COUNT(*) FROM quant_oos_task WHERE inst_id=? AND status IN ('SUCCEEDED','SEALED','COMPLETED')", id), at));
        return result;
    }

    private ObjectNode module(String name, boolean enabled, long evidenceCount, long at) {
        return mapper.createObjectNode().put("id", name).put("enabled", enabled)
                .put("adapterReady", enabled).put("evidenceCount", evidenceCount)
                .put("cutoff", at).put("automatic", true);
    }

    private long count(String sql, Object... args) {
        try {
            Long value = db.queryForObject(sql, Long.class, args);
            return value == null ? 0 : Math.max(0, value);
        } catch (RuntimeException ignored) {
            return 0;
        }
    }
}
