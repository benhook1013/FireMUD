-- Preserve opaque runtime-owner text and all immutable execution evidence.
-- Qualify the exact generated predecessor CHECK rather than guessing truncated names.
-- [jooq ignore start]
DO $owners$
DECLARE target TEXT; constraint_name TEXT; definition TEXT;
BEGIN
  FOREACH target IN ARRAY ARRAY['game_session_original_new_capacity_execution', 'game_session_capacity_evidence_charge'] LOOP
    SELECT c.conname, pg_get_constraintdef(c.oid) INTO STRICT constraint_name, definition
      FROM pg_constraint c JOIN pg_attribute a ON a.attrelid=c.conrelid AND a.attname='selected_owner_id'
      WHERE c.conrelid=(quote_ident(current_schema())||'.'||quote_ident(target))::regclass
        AND c.contype='c' AND c.conkey=ARRAY[a.attnum]::smallint[];
    IF position('^[A-Za-z0-9._:-]{1,120}$' IN definition)=0 THEN
      RAISE EXCEPTION 'Expected exact ASCII owner identity predecessor constraint';
    END IF;
    EXECUTE format('ALTER TABLE %I DROP CONSTRAINT %I', target, constraint_name);
    EXECUTE format($check$ALTER TABLE %I ADD CONSTRAINT %I CHECK (selected_owner_id <> '' AND btrim(selected_owner_id)=selected_owner_id)$check$, target, constraint_name);
  END LOOP;
END;
$owners$;

CREATE OR REPLACE FUNCTION gs_runtime_family_catalog_installers()
RETURNS TABLE (version TEXT, script TEXT)
LANGUAGE SQL IMMUTABLE SET search_path = pg_catalog AS $$
    VALUES
        ('1057','V1057__game_session_owner_runtime_family_catalog.sql'),
        ('1058','V1058__game_session_catalog_view_options.sql'),
        ('1059','V1059__private_lifecycle_preparation_after_catalog_allocation.sql'),
        ('1060','V1060__private_catalog_lifecycle_revisions.sql'),
        ('1061','V1061__private_fresh_runtime_identity_allocation.sql'),
        ('1062','V1062__private_preparation_source_protection.sql'),
        ('1063','V1063__original_new_tenant_capacity_execution.sql'),
        ('1065','V1065__original_new_capacity_owner_transfer_fencing.sql'),
        ('1065.0.12','V1065.0.12__align_capacity_runtime_owner_identity.sql');
$$;

INSERT INTO game_session_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT epoch,bytes,'sha256:'||encode(sha256(bytes),'hex') FROM (
    SELECT epoch,gs_runtime_family_catalog_bytes(epoch) AS bytes FROM (
        SELECT coalesce(max(catalog_epoch),0)+1 AS epoch FROM game_session_runtime_family_catalog_epoch
    ) next_epoch
) seal;
-- [jooq ignore stop]
