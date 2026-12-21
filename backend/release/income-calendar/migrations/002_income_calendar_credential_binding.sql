-- CoinScope V12 item 18 · bind sync state to a credential version (MySQL 8).
-- Apply only once to an existing item 18 table, in an isolated/approved database.
-- Never delete or rewrite quant_income_bill or quant_income_sync_state rows.

ALTER TABLE quant_income_sync_state
    MODIFY COLUMN status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    ADD COLUMN credential_version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL;
