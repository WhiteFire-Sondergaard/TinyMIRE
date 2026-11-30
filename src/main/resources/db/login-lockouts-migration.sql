-- Apply once to an earlier disposable typed-property database.
BEGIN;

CREATE TABLE login_failures (
    address INET NOT NULL,
    persona_id UUID REFERENCES personas(object_id) ON DELETE CASCADE,
    failed_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX login_failures_address_time ON login_failures(address, failed_at);
CREATE INDEX login_failures_time ON login_failures(failed_at);

CREATE TABLE login_ip_blocks (
    address INET PRIMARY KEY,
    expires_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX login_ip_blocks_expiry ON login_ip_blocks(expires_at);

CREATE TABLE login_persona_locks (
    persona_id UUID PRIMARY KEY REFERENCES personas(object_id) ON DELETE CASCADE,
    expires_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX login_persona_locks_expiry ON login_persona_locks(expires_at);

COMMIT;
