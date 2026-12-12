ALTER TABLE api_draft
    ADD COLUMN owner_api_id uuid,
    ADD COLUMN base_version_number integer,
    ADD CONSTRAINT ck_api_draft_working_owner
        CHECK ((owner_api_id IS NULL) = (base_version_number IS NULL)),
    ADD CONSTRAINT ck_api_draft_working_base CHECK (base_version_number > 0),
    ADD CONSTRAINT uq_api_draft_owner_id UNIQUE (owner_api_id, id),
    ADD CONSTRAINT fk_api_draft_base_version
        FOREIGN KEY (owner_api_id, base_version_number)
        REFERENCES api_config_version (api_id, version_number) MATCH FULL ON DELETE RESTRICT;

CREATE TABLE api_working_draft (
    api_id uuid NOT NULL CONSTRAINT pk_api_working_draft PRIMARY KEY,
    draft_id uuid NOT NULL CONSTRAINT uq_api_working_draft_source UNIQUE,
    CONSTRAINT fk_api_working_draft_api FOREIGN KEY (api_id)
        REFERENCES platform_api (api_id) ON DELETE RESTRICT,
    CONSTRAINT fk_api_working_draft_source FOREIGN KEY (api_id, draft_id)
        REFERENCES api_draft (owner_api_id, id) ON DELETE RESTRICT
);

-- 从目录核对 V8 的单列约束，避免误删其他快照约束。
DO $$
DECLARE
    old_constraint name;
BEGIN
    SELECT conname INTO STRICT old_constraint
    FROM pg_constraint
    WHERE conrelid = 'api_config_version'::regclass
      AND contype = 'c'
      AND pg_get_constraintdef(oid) = 'CHECK ((version_number = 1))';
    EXECUTE format('ALTER TABLE api_config_version DROP CONSTRAINT %I', old_constraint);
END
$$;

ALTER TABLE api_config_version
    ADD CONSTRAINT ck_api_config_version_positive CHECK (version_number > 0);
