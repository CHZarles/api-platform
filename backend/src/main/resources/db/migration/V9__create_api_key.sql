CREATE TABLE api_key (
    id uuid NOT NULL,
    owner_id bigint NOT NULL,
    secret_digest bytea NOT NULL,
    created_at timestamptz NOT NULL,
    revoked_at timestamptz,
    CONSTRAINT pk_api_key PRIMARY KEY (id),
    CONSTRAINT fk_api_key_owner FOREIGN KEY (owner_id) REFERENCES platform_user(id) ON DELETE RESTRICT,
    CONSTRAINT ck_api_key_secret_digest_length CHECK (octet_length(secret_digest) = 32),
    CONSTRAINT uk_api_key_secret_digest UNIQUE (secret_digest)
);

CREATE INDEX ix_api_key_owner_id ON api_key (owner_id, id);
