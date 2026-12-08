ALTER TABLE api_draft ADD COLUMN revision bigint NOT NULL DEFAULT 0
    CHECK (revision >= 0 AND revision <= 9007199254740991);
