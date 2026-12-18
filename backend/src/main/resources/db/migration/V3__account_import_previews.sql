CREATE TABLE account_import_preview (
    id UUID PRIMARY KEY,
    created_by UUID NOT NULL REFERENCES app_user(id),
    file_name VARCHAR(255) NOT NULL,
    rows_json JSONB NOT NULL CHECK (jsonb_typeof(rows_json) = 'array'),
    row_count INTEGER NOT NULL CHECK (row_count > 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMPTZ NOT NULL,
    confirmed_at TIMESTAMPTZ,
    CHECK (expires_at > created_at)
);
CREATE INDEX idx_account_import_preview_owner ON account_import_preview(created_by, created_at);
