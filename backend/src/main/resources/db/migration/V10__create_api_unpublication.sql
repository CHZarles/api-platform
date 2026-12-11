CREATE TABLE api_unpublication (
    api_id uuid PRIMARY KEY,
    version_number integer NOT NULL DEFAULT 1 CHECK (version_number = 1),
    CONSTRAINT fk_api_unpublication_version
        FOREIGN KEY (api_id, version_number)
        REFERENCES api_config_version (api_id, version_number)
        ON DELETE RESTRICT
);
