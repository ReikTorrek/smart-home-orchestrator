CREATE TABLE rin_memory.automation (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id text NOT NULL,
    status text NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'ACTIVE', 'DISABLED')),
    rule jsonb NOT NULL
);

CREATE TABLE rin_memory.automation_run (
    rule_id bigint NOT NULL REFERENCES rin_memory.automation(id),
    event_key text NOT NULL,
    started_at timestamptz NOT NULL DEFAULT now(),
    outcome text NOT NULL DEFAULT 'UNKNOWN',
    result jsonb,
    PRIMARY KEY (rule_id, event_key)
);

CREATE INDEX automation_history ON rin_memory.automation_run (rule_id, started_at DESC);
