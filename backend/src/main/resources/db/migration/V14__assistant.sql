-- Only bounded intent history and local references, never report bodies or tool result lists.
CREATE TABLE assistant_chat (
    id uuid PRIMARY KEY,
    owner_id uuid NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    auth_version bigint NOT NULL,
    role text NOT NULL,
    context jsonb NOT NULL DEFAULT '{"history":[],"sessions":[],"students":[]}',
    running uuid,
    touched timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX assistant_chat_age ON assistant_chat(touched);

CREATE TABLE assistant_turn (
    chat_id uuid NOT NULL REFERENCES assistant_chat(id) ON DELETE CASCADE,
    request_id uuid NOT NULL,
    fingerprint text NOT NULL,
    tool text,
    state text NOT NULL CHECK (state IN ('RUNNING','ANSWERED','FAILED','PENDING','DISMISSED','DONE')),
    action_id uuid UNIQUE,
    preview jsonb,
    expires_at timestamptz,
    PRIMARY KEY(chat_id,request_id)
);
CREATE UNIQUE INDEX assistant_one_pending ON assistant_turn(chat_id) WHERE state='PENDING';
