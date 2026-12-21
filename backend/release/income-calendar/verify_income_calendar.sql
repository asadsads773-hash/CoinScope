-- Read-only checks for V12 item 18. Run only against the isolated test database.
-- Replace :environment and :account_id with the non-secret identifiers under test.

SELECT environment, account_id, status, phase, covered_from, covered_to,
       last_success_at, last_error, pages, inserted_count, duplicate_count, credential_version
FROM quant_income_sync_state
WHERE environment = :environment AND account_id = :account_id;

SELECT COUNT(*) AS bill_count,
       SUM(CASE WHEN type = '2' THEN 1 ELSE 0 END) AS trade_bill_count,
       SUM(CASE WHEN type = '8' OR sub_type IN ('173','174') THEN 1 ELSE 0 END) AS funding_bill_count,
       SUM(CASE WHEN type = '1' AND sub_type IN ('11','12') THEN 1 ELSE 0 END) AS transfer_bill_count,
       SUM(CASE WHEN type = '2' THEN pnl + COALESCE(fee, 0)
                WHEN type = '8' OR sub_type IN ('173','174') THEN pnl + COALESCE(fee, 0)
                ELSE 0 END) AS calendar_net_pnl
FROM quant_income_bill
WHERE environment = :environment AND account_id = :account_id
  AND ts >= :from_ms AND ts < :to_ms;

SELECT beijing_date, COUNT(*) AS bill_count,
       SUM(CASE WHEN type IN ('2','8') OR sub_type IN ('173','174') THEN pnl + COALESCE(fee, 0) ELSE 0 END) AS net_pnl
FROM quant_income_bill
WHERE environment = :environment AND account_id = :account_id
  AND ts >= :from_ms AND ts < :to_ms
GROUP BY beijing_date ORDER BY beijing_date;
