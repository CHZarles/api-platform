CREATE TABLE api_draft (
    id uuid NOT NULL CONSTRAINT pk_api_draft PRIMARY KEY,
    name varchar(128) NOT NULL CHECK (char_length(name) > 0),
    description varchar(4096),
    method varchar(8) CHECK (method = 'GET'),
    upstream_base_url text,
    upstream_path text,
    input_fields_json text,
    upstream_auth varchar(8) CHECK (upstream_auth = 'NONE'),
    timeout_seconds integer CHECK (timeout_seconds BETWEEN 1 AND 120),
    request_example text,
    response_example text
);
