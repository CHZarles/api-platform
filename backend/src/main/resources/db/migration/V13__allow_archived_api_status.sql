DO $$
DECLARE
    old_constraint name;
BEGIN
    SELECT conname INTO STRICT old_constraint
    FROM pg_constraint
    WHERE conrelid = 'platform_api'::regclass
      AND contype = 'c'
      AND pg_get_constraintdef(oid) = $check$CHECK (((status)::text = ANY ((ARRAY['PUBLISHED'::character varying, 'UNPUBLISHED'::character varying])::text[])))$check$;
    EXECUTE format('ALTER TABLE platform_api DROP CONSTRAINT %I', old_constraint);
END
$$;

ALTER TABLE platform_api
    ADD CONSTRAINT ck_platform_api_status CHECK (status IN ('PUBLISHED', 'UNPUBLISHED', 'ARCHIVED'));
