ALTER TABLE api_draft
    DROP CONSTRAINT ck_api_draft_method,
    ADD CONSTRAINT ck_api_draft_method CHECK (method IN ('GET', 'POST', 'PUT', 'PATCH', 'DELETE'));

ALTER TABLE api_config_version
    DROP CONSTRAINT ck_api_config_version_method,
    ADD CONSTRAINT ck_api_config_version_method CHECK (method IN ('GET', 'POST', 'PUT', 'PATCH', 'DELETE'));
