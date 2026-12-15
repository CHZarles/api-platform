DO $$
DECLARE
    target_table regclass;
    old_constraint name;
BEGIN
    FOREACH target_table IN ARRAY ARRAY['api_draft'::regclass, 'api_config_version'::regclass]
    LOOP
        SELECT constraint_info.conname INTO STRICT old_constraint
        FROM pg_constraint constraint_info
        JOIN pg_attribute column_info ON column_info.attrelid = constraint_info.conrelid
            AND constraint_info.conkey = ARRAY[column_info.attnum]
        WHERE constraint_info.conrelid = target_table AND constraint_info.contype = 'c'
          AND column_info.attname = 'upstream_auth'
          AND pg_get_expr(constraint_info.conbin, constraint_info.conrelid) = '((upstream_auth)::text = ''NONE''::text)';

        EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', target_table, old_constraint);
    END LOOP;
END $$;

ALTER TABLE api_draft ADD COLUMN upstream_token_ciphertext bytea,
    ADD CONSTRAINT ck_api_draft_upstream_auth CHECK (
        (upstream_auth IS NULL AND upstream_token_ciphertext IS NULL)
        OR (upstream_auth IS NOT NULL AND (
            (upstream_auth = 'NONE' AND upstream_token_ciphertext IS NULL)
            OR (upstream_auth = 'BEARER' AND (upstream_token_ciphertext IS NULL OR octet_length(upstream_token_ciphertext) >= 30))
        ))
    );

ALTER TABLE api_config_version ADD COLUMN upstream_token_ciphertext bytea,
    ADD CONSTRAINT ck_api_config_version_upstream_auth CHECK (
        upstream_auth IS NOT NULL AND (
            (upstream_auth = 'NONE' AND upstream_token_ciphertext IS NULL)
            OR (upstream_auth = 'BEARER' AND upstream_token_ciphertext IS NOT NULL AND octet_length(upstream_token_ciphertext) >= 30)
        )
    );
