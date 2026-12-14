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
          AND column_info.attname = 'method'
          AND pg_get_expr(constraint_info.conbin, constraint_info.conrelid) = '((method)::text = ''GET''::text)';

        EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', target_table, old_constraint);
    END LOOP;
END $$;

ALTER TABLE api_draft ADD CONSTRAINT ck_api_draft_method CHECK (method IN ('GET', 'POST'));
ALTER TABLE api_config_version ADD CONSTRAINT ck_api_config_version_method CHECK (method IN ('GET', 'POST'));
