ALTER TABLE defense_report_summary_attempt
    ADD COLUMN extracted_at TIMESTAMPTZ,
    ADD COLUMN extraction_ms BIGINT,
    ADD COLUMN first_evidence_at TIMESTAMPTZ,
    ADD COLUMN all_evidence_at TIMESTAMPTZ,
    ADD COLUMN summary_ready_at TIMESTAMPTZ,
    ADD COLUMN model_calls INTEGER,
    ADD COLUMN token_usage_complete BOOLEAN,
    ADD COLUMN cached_prompt_tokens INTEGER,
    ADD COLUMN cache_usage_complete BOOLEAN,
    ADD COLUMN proposed_claims INTEGER,
    ADD COLUMN checked_claims INTEGER,
    ADD COLUMN accepted_claims INTEGER,
    ADD COLUMN rejected_by_rules INTEGER;
