CREATE TABLE platform_api (
    api_id uuid NOT NULL CONSTRAINT pk_platform_api PRIMARY KEY,
    current_version_number integer NOT NULL CHECK (current_version_number > 0),
    status varchar(16) NOT NULL CHECK (status IN ('PUBLISHED', 'UNPUBLISHED')),
    CONSTRAINT fk_platform_api_current_version
        FOREIGN KEY (api_id, current_version_number)
        REFERENCES api_config_version (api_id, version_number)
        ON DELETE NO ACTION DEFERRABLE INITIALLY DEFERRED
);

INSERT INTO platform_api (api_id, current_version_number, status)
SELECT v.api_id, v.version_number,
       CASE WHEN u.api_id IS NULL THEN 'PUBLISHED' ELSE 'UNPUBLISHED' END
FROM api_config_version v
LEFT JOIN api_unpublication u ON u.api_id = v.api_id
WHERE v.version_number = 1;

-- 在移除旧状态表之前校验所有版本及下架事实的双向集合。
DO $$
BEGIN
    IF (SELECT count(*) FROM platform_api) <> (SELECT count(*) FROM api_config_version)
       OR EXISTS (
           SELECT api_id, version_number FROM api_config_version
           EXCEPT SELECT api_id, current_version_number FROM platform_api
       )
       OR EXISTS (
           SELECT api_id, current_version_number FROM platform_api
           EXCEPT SELECT api_id, version_number FROM api_config_version
       )
       OR EXISTS (
           SELECT api_id, version_number FROM api_unpublication
           EXCEPT SELECT api_id, current_version_number FROM platform_api WHERE status = 'UNPUBLISHED'
       )
       OR EXISTS (
           SELECT api_id, current_version_number FROM platform_api WHERE status = 'UNPUBLISHED'
           EXCEPT SELECT api_id, version_number FROM api_unpublication
       ) THEN
        RAISE EXCEPTION 'API identity backfill does not preserve V10 state';
    END IF;
END
$$;

SET CONSTRAINTS fk_platform_api_current_version IMMEDIATE;

ALTER TABLE api_config_version
    ADD CONSTRAINT fk_api_config_version_api FOREIGN KEY (api_id)
        REFERENCES platform_api (api_id) ON DELETE RESTRICT;

DROP TABLE api_unpublication;
