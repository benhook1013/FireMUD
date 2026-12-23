-- No backfill: an existing historical selection never establishes a new ordinary invocation.
CREATE TABLE game_design_ordinary_dev_publication_invocation (
    canonical_tenant_id UUID NOT NULL,
    canonical_version_id UUID NOT NULL,
    publish_request_id VARCHAR(1024) NOT NULL,
    selection_digest VARCHAR(71) NOT NULL,
    game_logic_intake_id UUID NOT NULL,
    entity_intake_id UUID NOT NULL,
    automation_intake_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (canonical_tenant_id, canonical_version_id),
    FOREIGN KEY (canonical_tenant_id, canonical_version_id, publish_request_id)
        REFERENCES game_design_authored_draft_publish_selection
        (canonical_tenant_id, canonical_version_id, publish_request_id) ON DELETE RESTRICT,
    CHECK (selection_digest ~ '^sha256:[0-9a-f]{64}$'),
    CHECK (game_logic_intake_id <> '00000000-0000-0000-0000-000000000000'::UUID
        AND entity_intake_id <> '00000000-0000-0000-0000-000000000000'::UUID
        AND automation_intake_id <> '00000000-0000-0000-0000-000000000000'::UUID
        AND game_logic_intake_id <> entity_intake_id
        AND game_logic_intake_id <> automation_intake_id
        AND entity_intake_id <> automation_intake_id),
    UNIQUE (canonical_tenant_id, game_logic_intake_id),
    UNIQUE (canonical_tenant_id, entity_intake_id),
    UNIQUE (canonical_tenant_id, automation_intake_id)
);

-- [jooq ignore start]
CREATE FUNCTION enforce_gd_ordinary_dev_publication_invocation() RETURNS trigger AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'Ordinary-dev publication invocation is immutable and retained'
            USING ERRCODE = 'check_violation';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM game_design_authored_draft_publish_selection s
        WHERE s.canonical_tenant_id = NEW.canonical_tenant_id
          AND s.canonical_version_id = NEW.canonical_version_id
          AND s.publish_request_id = NEW.publish_request_id
          AND s.selection_digest = NEW.selection_digest
          AND s.xmin = pg_current_xact_id()::xid
    ) THEN
        RAISE EXCEPTION 'Ordinary-dev invocation requires a first exact selection in the same transaction'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_gd_ordinary_dev_publication_invocation
    BEFORE INSERT OR UPDATE OR DELETE ON game_design_ordinary_dev_publication_invocation
    FOR EACH ROW EXECUTE FUNCTION enforce_gd_ordinary_dev_publication_invocation();

CREATE TRIGGER trg_gd_ordinary_dev_publication_invocation_no_truncate
    BEFORE TRUNCATE ON game_design_ordinary_dev_publication_invocation
    FOR EACH STATEMENT EXECUTE FUNCTION enforce_gd_ordinary_dev_publication_invocation();
-- [jooq ignore stop]
