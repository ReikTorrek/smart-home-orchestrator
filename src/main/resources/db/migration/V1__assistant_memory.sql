CREATE TABLE rin_memory.conversation_turn (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id text NOT NULL,
    channel text NOT NULL,
    conversation_id text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    turn jsonb NOT NULL
);

CREATE INDEX conversation_history ON rin_memory.conversation_turn
    (user_id, channel, conversation_id, id DESC);

CREATE TABLE rin_memory.user_fact (
    user_id text NOT NULL,
    kind text NOT NULL CHECK (kind IN ('ALIAS', 'PREFERENCE')),
    name text NOT NULL CHECK (length(name) BETWEEN 1 AND 64),
    value text NOT NULL CHECK (length(value) BETWEEN 1 AND 256),
    PRIMARY KEY (user_id, kind, name)
);
