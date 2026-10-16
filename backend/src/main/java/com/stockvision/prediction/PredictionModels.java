package com.stockvision.prediction;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;

public final class PredictionModels {
    private PredictionModels() { }
    public record Strategy(String id, String name, Instant createdAt, JsonNode config) { }
    public record Model(String id, String strategyId, Instant createdAt, JsonNode result) { }
    public record Prediction(String id, String strategyId, String modelId, Instant createdAt,
                             JsonNode result, JsonNode outcome) { }
    public record Task(String id, String kind, String status, String strategyId, Instant createdAt,
                       Instant updatedAt, String error, JsonNode result) { }
    public record Data(int count, Long firstTime, Long lastTime, int gaps, int contiguousCount, JsonNode latestCandles) { }
    public record Service(boolean available) { }
    public record State(String instrument, String bar, JsonNode defaults, Data data,
                        List<Strategy> strategies, List<Model> models, List<Prediction> predictions,
                        List<Task> tasks, List<Task> backtests, Service service) { }
    record Work(String owner, Task task, JsonNode input) { }
}
