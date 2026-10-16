package com.stockvision.prediction;

import static com.stockvision.prediction.PredictionModels.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class PredictionRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    PredictionRepository(JdbcTemplate jdbc, ObjectMapper mapper, PredictionSchema schema) {
        this.jdbc = jdbc; this.mapper = mapper;
    }
    void failInflight(Instant now) {
        jdbc.update("UPDATE prediction_task SET status='FAILED',error=?,updated_at=? WHERE status IN ('QUEUED','RUNNING')",
                "服务已重启，任务未完成；请重新提交。", Timestamp.from(now));
    }
    List<Strategy> strategies(String owner) { return jdbc.query("SELECT * FROM prediction_strategy WHERE owner_id=? ORDER BY created_at DESC,id DESC LIMIT 100", this::strategy, owner); }
    Strategy strategy(String owner, String id) {
        return jdbc.query("SELECT * FROM prediction_strategy WHERE owner_id=? AND id=?", this::strategy, owner, id).stream().findFirst().orElse(null);
    }
    void insertStrategy(String owner, Strategy s) {
        jdbc.update("INSERT INTO prediction_strategy(id,owner_id,name,config_json,created_at) VALUES(?,?,?,?,?)", s.id(), owner, s.name(), json(s.config()), Timestamp.from(s.createdAt()));
    }
    List<Model> models(String owner) { return jdbc.query("SELECT * FROM prediction_model WHERE owner_id=? ORDER BY created_at DESC,id DESC LIMIT 20", this::model, owner); }
    Model model(String owner, String id) {
        return jdbc.query("SELECT * FROM prediction_model WHERE owner_id=? AND id=?", this::model, owner, id).stream().findFirst().orElse(null);
    }
    void insertModel(String owner, Model m) {
        jdbc.update("INSERT INTO prediction_model(id,owner_id,strategy_id,result_json,created_at) VALUES(?,?,?,?,?)", m.id(), owner, m.strategyId(), json(m.result()), Timestamp.from(m.createdAt()));
    }
    List<Prediction> predictions(String owner) { return jdbc.query("SELECT * FROM prediction_record WHERE owner_id=? ORDER BY created_at DESC,id DESC LIMIT 50", this::prediction, owner); }
    List<Pending> pending() { return jdbc.query("SELECT * FROM prediction_record WHERE resolved=FALSE ORDER BY created_at LIMIT 500", (r,n) -> new Pending(r.getString("owner_id"), prediction(r,n))); }
    void insertPrediction(String owner, Prediction p) {
        jdbc.update("INSERT INTO prediction_record(id,owner_id,strategy_id,model_id,result_json,outcome_json,created_at) VALUES(?,?,?,?,?,?,?)", p.id(), owner, p.strategyId(), p.modelId(), json(p.result()), json(p.outcome()), Timestamp.from(p.createdAt()));
    }
    void resolve(String owner, String id, JsonNode outcome) { jdbc.update("UPDATE prediction_record SET outcome_json=?,resolved=TRUE WHERE owner_id=? AND id=? AND resolved=FALSE", json(outcome), owner, id); }
    List<Task> tasks(String owner) { return jdbc.query("SELECT * FROM prediction_task WHERE owner_id=? ORDER BY created_at DESC,id DESC LIMIT 20", this::task, owner); }
    List<Task> backtests(String owner) {
        return jdbc.query("""
            SELECT t.* FROM prediction_backtest b JOIN prediction_task t ON t.id=b.task_id
            WHERE b.owner_id=? AND t.owner_id=? AND t.status='SUCCEEDED'
            ORDER BY b.created_at DESC,b.id DESC LIMIT 20
            """, this::task, owner, owner);
    }
    Task task(String owner, String id) { return jdbc.query("SELECT * FROM prediction_task WHERE owner_id=? AND id=?", this::task, owner, id).stream().findFirst().orElse(null); }
    int activeTaskCount() { return jdbc.queryForObject("SELECT COUNT(*) FROM prediction_task WHERE status IN ('QUEUED','RUNNING')", Integer.class); }
    boolean strategyTaskExists(String owner, String strategyId, String kind) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM prediction_task WHERE owner_id=? AND strategy_id=? AND kind=? AND status IN ('QUEUED','RUNNING')", Integer.class, owner, strategyId, kind) > 0;
    }
    void insertTask(String owner, Task t, JsonNode input) {
        jdbc.update("INSERT INTO prediction_task(id,owner_id,kind,status,strategy_id,input_json,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?)", t.id(), owner, t.kind(), t.status(), t.strategyId(), json(input), Timestamp.from(t.createdAt()), Timestamp.from(t.updatedAt()));
    }
    Work nextQueued() { return jdbc.query("SELECT * FROM prediction_task WHERE status='QUEUED' ORDER BY created_at,id LIMIT 1", (r,n) -> new Work(r.getString("owner_id"), task(r,n), parse(r.getString("input_json")))).stream().findFirst().orElse(null); }
    boolean claim(String owner, String id, Instant now) { return jdbc.update("UPDATE prediction_task SET status='RUNNING',updated_at=? WHERE owner_id=? AND id=? AND status='QUEUED'", Timestamp.from(now), owner, id) == 1; }
    void finish(String owner, String id, String status, JsonNode result, String error, Instant now) {
        jdbc.update("UPDATE prediction_task SET status=?,result_json=?,error=?,updated_at=? WHERE owner_id=? AND id=?", status, result == null ? null : json(result), error, Timestamp.from(now), owner, id);
    }
    void insertBacktest(String owner, String strategyId, String taskId, JsonNode result, Instant now) {
        jdbc.update("INSERT INTO prediction_backtest(id,owner_id,strategy_id,task_id,report_json,created_at) VALUES(?,?,?,?,?,?)", java.util.UUID.randomUUID().toString(), owner, strategyId, taskId, json(result), Timestamp.from(now));
    }
    private Strategy strategy(ResultSet r, int n) throws SQLException { return new Strategy(r.getString("id"), r.getString("name"), instant(r,"created_at"), parse(r.getString("config_json"))); }
    private Model model(ResultSet r, int n) throws SQLException { return new Model(r.getString("id"), r.getString("strategy_id"), instant(r,"created_at"), parse(r.getString("result_json"))); }
    private Prediction prediction(ResultSet r, int n) throws SQLException { return new Prediction(r.getString("id"), r.getString("strategy_id"), r.getString("model_id"), instant(r,"created_at"), parse(r.getString("result_json")), parse(r.getString("outcome_json"))); }
    private Task task(ResultSet r, int n) throws SQLException { return new Task(r.getString("id"),r.getString("kind"),r.getString("status"),r.getString("strategy_id"),instant(r,"created_at"),instant(r,"updated_at"),r.getString("error"),parse(r.getString("result_json"))); }
    private Instant instant(ResultSet r, String column) throws SQLException { return r.getTimestamp(column).toInstant(); }
    private String json(JsonNode node) { return node.toString(); }
    private JsonNode parse(String text) { try { return text == null ? null : mapper.readTree(text); } catch (Exception e) { throw new IllegalStateException("Invalid stored prediction JSON", e); } }
    record Pending(String owner, Prediction prediction) { }
}
