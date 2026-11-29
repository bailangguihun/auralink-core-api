CREATE TABLE catalog_admin_audit (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    actor_id BIGINT NOT NULL REFERENCES catalog_users(id),
    actor_username TEXT NOT NULL,
    action TEXT NOT NULL,
    target TEXT NOT NULL,
    detail JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX catalog_admin_audit_actor_idx ON catalog_admin_audit(actor_id);

CREATE TABLE catalog_admin_imports (
    id UUID PRIMARY KEY,
    label TEXT NOT NULL,
    source_namespace TEXT NOT NULL,
    rights TEXT NOT NULL,
    created_by BIGINT NOT NULL REFERENCES catalog_users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    version BIGINT NOT NULL DEFAULT 0,
    workbook_name TEXT,
    workbook_hash CHAR(64),
    mapping JSONB,
    CHECK ((workbook_hash IS NULL) = (workbook_name IS NULL)),
    CHECK (workbook_hash IS NULL OR workbook_hash ~ '^[0-9a-f]{64}$')
);
CREATE INDEX catalog_admin_imports_created_by_idx ON catalog_admin_imports(created_by);

CREATE TABLE catalog_admin_mappings (
    source_namespace TEXT PRIMARY KEY,
    header_signature CHAR(64) NOT NULL,
    mapping JSONB NOT NULL
);

CREATE TABLE catalog_admin_import_files (
    import_id UUID NOT NULL REFERENCES catalog_admin_imports(id),
    logical_path TEXT NOT NULL,
    sha256 CHAR(64) NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    extension TEXT NOT NULL CHECK (extension IN ('jpg', 'png')),
    byte_count BIGINT NOT NULL CHECK (byte_count > 0),
    PRIMARY KEY (import_id, logical_path)
);

CREATE TABLE catalog_admin_import_choices (
    import_id UUID NOT NULL REFERENCES catalog_admin_imports(id),
    row_number INTEGER NOT NULL CHECK (row_number > 0),
    logical_path TEXT NOT NULL,
    PRIMARY KEY (import_id, row_number),
    FOREIGN KEY (import_id, logical_path) REFERENCES catalog_admin_import_files(import_id, logical_path)
);
CREATE INDEX catalog_admin_import_choices_file_idx ON catalog_admin_import_choices(import_id, logical_path);

CREATE TABLE catalog_admin_publications (
    import_id UUID NOT NULL REFERENCES catalog_admin_imports(id),
    request_id UUID NOT NULL,
    batch_id UUID NOT NULL UNIQUE REFERENCES catalog_batches(batch_id),
    row_numbers JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (import_id, request_id)
);

CREATE TABLE catalog_admin_published_rows (
    import_id UUID NOT NULL,
    request_id UUID NOT NULL,
    row_number INTEGER NOT NULL CHECK (row_number > 0),
    source_key TEXT NOT NULL UNIQUE,
    painting_id UUID NOT NULL UNIQUE REFERENCES catalog_paintings(public_id),
    withdrawn_at TIMESTAMPTZ,
    PRIMARY KEY (import_id, row_number),
    FOREIGN KEY (import_id, request_id) REFERENCES catalog_admin_publications(import_id, request_id)
);
CREATE INDEX catalog_admin_published_rows_receipt_idx ON catalog_admin_published_rows(import_id, request_id);
