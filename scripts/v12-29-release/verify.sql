SELECT environment, account_id, observation_id, session_id, strategy_version_id,
       start_at, frozen_at, min_duration_days, min_closed_trades,
       min_net_profit_usdt, max_trading_cost_usdt, max_realized_drawdown_usdt,
       max_evidence_gap_seconds
FROM quant_forward_observation
WHERE environment='DEMO'
ORDER BY frozen_at DESC
LIMIT 20;

SELECT observation_id, sampled_at, session_status, ledger_status,
       ledger_covered_from, ledger_covered_to, strategy_version_id, evidence_digest
FROM quant_forward_observation_sample
ORDER BY sampled_at DESC
LIMIT 50;

SELECT environment, account_id, session_id, client_order_id, strategy_version_id
FROM quant_forward_order_version
WHERE environment='DEMO'
ORDER BY observed_at DESC
LIMIT 50;

SELECT 'REAL_FORWARD_OBSERVATIONS' AS check_name, COUNT(*) AS violation_count
FROM quant_forward_observation
WHERE environment<>'DEMO';
