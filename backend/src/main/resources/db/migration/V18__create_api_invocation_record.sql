CREATE TABLE api_invocation_record (
    id UUID NOT NULL,
    owner_id BIGINT NOT NULL,
    api_id UUID NOT NULL,
    version_number INTEGER NOT NULL CHECK (version_number > 0),
    started_at TIMESTAMPTZ NOT NULL,
    state VARCHAR(16) NOT NULL,
    http_status INTEGER,
    response_source VARCHAR(8),
    duration_ms BIGINT,
    error_code VARCHAR(40),
    upstream_attempted BOOLEAN,
    CONSTRAINT pk_api_invocation_record PRIMARY KEY (id),
    CONSTRAINT fk_invocation_record_owner FOREIGN KEY (owner_id) REFERENCES platform_user(id) ON DELETE RESTRICT,
    CONSTRAINT fk_invocation_record_version FOREIGN KEY (api_id, version_number)
        REFERENCES api_config_version(api_id, version_number) ON DELETE RESTRICT,
    CONSTRAINT ck_invocation_record_result CHECK (
        (state = 'UNCONFIRMED' AND http_status IS NULL AND response_source IS NULL
            AND duration_ms IS NULL AND error_code IS NULL AND upstream_attempted IS NULL)
        OR (state = 'COMPLETED' AND http_status IS NOT NULL AND response_source IS NOT NULL
            AND duration_ms IS NOT NULL AND duration_ms BETWEEN 0 AND 9007199254740991
            AND upstream_attempted IS NOT NULL AND (
                (response_source = 'upstream' AND upstream_attempted AND (
                    (http_status BETWEEN 200 AND 299 AND http_status <> 206 AND error_code IS NULL)
                    OR (http_status BETWEEN 400 AND 599 AND http_status NOT IN (401, 405)
                        AND error_code IS NOT NULL AND error_code = 'UPSTREAM_HTTP_ERROR')
                ))
                OR (response_source = 'platform' AND error_code IS NOT NULL AND (
                    (NOT upstream_attempted AND (
                        (http_status = 400 AND error_code = 'INVALID_INVOCATION_REQUEST')
                        OR (http_status = 405 AND error_code = 'INVOCATION_METHOD_NOT_ALLOWED')
                        OR (http_status = 422 AND error_code = 'INVOCATION_INPUT_INVALID')
                    ))
                    OR (upstream_attempted AND (
                        (http_status = 500 AND error_code = 'INVOCATION_FAILED')
                        OR (http_status = 504 AND error_code = 'UPSTREAM_TIMEOUT')
                        OR (http_status = 502 AND error_code IN (
                            'UPSTREAM_CONNECTION_FAILED', 'UPSTREAM_RESPONSE_INVALID', 'UPSTREAM_REDIRECT_REJECTED'
                        ))
                    ))
                ))
            ))
    )
);

CREATE INDEX ix_invocation_record_owner_started ON api_invocation_record (owner_id, started_at DESC, id DESC);
CREATE INDEX ix_invocation_record_started ON api_invocation_record (started_at DESC, id DESC);
