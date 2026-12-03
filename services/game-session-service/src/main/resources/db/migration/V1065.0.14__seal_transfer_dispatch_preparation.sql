-- Historical UUID-only dispatches remain unknown-effect read-only recovery.
-- Each issued nonce permits one PREPARE submission; only its observed winning receipt may be sealed.
-- [jooq ignore start]
ALTER TABLE game_session_region_owner_transfer_item
    ADD COLUMN fence_prepare_ids UUID[],
    ADD COLUMN fence_prepare_seal UUID,
    ADD COLUMN fence_apply_issued BOOLEAN NOT NULL DEFAULT false,
    ADD CONSTRAINT gs_region_dispatch_prepare_tuple CHECK (
        (fence_prepare_ids IS NULL AND fence_prepare_seal IS NULL AND NOT fence_apply_issued)
        OR (fence_prepare_ids IS NOT NULL AND fence_dispatch_id IS NOT NULL AND cardinality(fence_prepare_ids) BETWEEN 0 AND 16
            AND (fence_prepare_seal IS NULL OR fence_prepare_seal=ANY(fence_prepare_ids))
            AND (NOT fence_apply_issued OR fence_prepare_seal IS NOT NULL)));

CREATE FUNCTION preserve_gs_region_dispatch_preparation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE parent game_session_region_owner_transfer%ROWTYPE; nonce UUID;
BEGIN
    IF TG_OP='INSERT' THEN
        IF NEW.fence_prepare_ids IS NOT NULL OR NEW.fence_prepare_seal IS NOT NULL THEN
            RAISE EXCEPTION 'Preparation requires retained dispatch custody' USING ERRCODE='23514';
        END IF;
        RETURN NEW;
    END IF;
    IF ROW(NEW.fence_prepare_ids,NEW.fence_prepare_seal)
       IS NOT DISTINCT FROM ROW(OLD.fence_prepare_ids,OLD.fence_prepare_seal) THEN
        IF NEW.fence_readback IS NOT NULL AND NEW.fence_prepare_ids IS NOT NULL
           AND NEW.fence_prepare_seal IS NULL THEN
            RAISE EXCEPTION 'Preparation must be sealed before retained effect' USING ERRCODE='23514';
        END IF;
        RETURN NEW;
    END IF;
    IF current_setting('transaction_isolation') <> 'read committed'
       OR OLD.fence_readback IS NOT NULL OR OLD.fence_prepare_seal IS NOT NULL
       OR (OLD.fence_dispatch_id IS NOT NULL AND OLD.fence_prepare_ids IS NULL)
       OR NEW.fence_prepare_ids IS NULL OR NEW.fence_dispatch_id IS NULL
       OR (cardinality(NEW.fence_prepare_ids)>0 AND array_lower(NEW.fence_prepare_ids,1)<>1)
       OR array_position(NEW.fence_prepare_ids,NULL) IS NOT NULL
       OR cardinality(NEW.fence_prepare_ids)>16
       OR (SELECT count(DISTINCT x) FROM unnest(NEW.fence_prepare_ids) x)<>cardinality(NEW.fence_prepare_ids) THEN
        RAISE EXCEPTION 'Historical or sealed dispatch cannot be rearmed' USING ERRCODE='23514';
    END IF;
    FOREACH nonce IN ARRAY NEW.fence_prepare_ids LOOP
        IF nonce='00000000-0000-0000-0000-000000000000'::uuid THEN
            RAISE EXCEPTION 'Preparation nonce must be nonzero' USING ERRCODE='23514';
        END IF;
    END LOOP;
    IF OLD.fence_prepare_ids IS NULL THEN
        IF cardinality(NEW.fence_prepare_ids)<>0 OR NEW.fence_prepare_seal IS NOT NULL THEN
            RAISE EXCEPTION 'Dispatch starts with no preparation submission' USING ERRCODE='23514';
        END IF;
    ELSIF NEW.fence_prepare_seal IS NOT NULL THEN
        IF NEW.fence_prepare_ids IS DISTINCT FROM OLD.fence_prepare_ids
           OR NOT (NEW.fence_prepare_seal=ANY(OLD.fence_prepare_ids)) THEN
            RAISE EXCEPTION 'Only an issued observed nonce can be sealed' USING ERRCODE='23514';
        END IF;
    ELSIF cardinality(NEW.fence_prepare_ids)<>cardinality(OLD.fence_prepare_ids)+1
       OR (cardinality(OLD.fence_prepare_ids)>0 AND
           NEW.fence_prepare_ids[1:cardinality(OLD.fence_prepare_ids)] IS DISTINCT FROM OLD.fence_prepare_ids) THEN
        RAISE EXCEPTION 'Preparation history is append-only and bounded' USING ERRCODE='23514';
    END IF;
    SELECT * INTO STRICT parent FROM game_session_region_owner_transfer
        WHERE transfer_id=NEW.transfer_id FOR UPDATE;
    IF parent.state <> 'FROZEN' OR NEW.fence_readback IS NOT NULL THEN
        RAISE EXCEPTION 'Dispatch preparation requires frozen unsettled transfer' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_region_dispatch_prepare_guard BEFORE INSERT OR UPDATE
    ON game_session_region_owner_transfer_item
    FOR EACH ROW EXECUTE FUNCTION preserve_gs_region_dispatch_preparation();
CREATE FUNCTION preserve_gs_region_dispatch_apply() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE parent game_session_region_owner_transfer%ROWTYPE;
BEGIN
    IF TG_OP='INSERT' THEN
        IF NEW.fence_apply_issued THEN
            RAISE EXCEPTION 'Apply requires acknowledged issuance' USING ERRCODE='23514';
        END IF;
        RETURN NEW;
    END IF;
    IF OLD.fence_apply_issued AND NOT NEW.fence_apply_issued THEN
        RAISE EXCEPTION 'Apply issuance cannot be reset' USING ERRCODE='23514';
    END IF;
    IF NOT OLD.fence_apply_issued AND NEW.fence_apply_issued THEN
        IF current_setting('transaction_isolation') <> 'read committed'
           OR OLD.fence_prepare_seal IS NULL OR OLD.fence_readback IS NOT NULL
           OR ROW(NEW.fence_prepare_ids,NEW.fence_prepare_seal,NEW.fence_dispatch_id)
              IS DISTINCT FROM ROW(OLD.fence_prepare_ids,OLD.fence_prepare_seal,OLD.fence_dispatch_id) THEN
            RAISE EXCEPTION 'Apply requires exact sealed preparation' USING ERRCODE='23514';
        END IF;
        SELECT * INTO STRICT parent FROM game_session_region_owner_transfer
            WHERE transfer_id=NEW.transfer_id FOR UPDATE;
        IF parent.state <> 'FROZEN' THEN
            RAISE EXCEPTION 'Apply requires frozen transfer' USING ERRCODE='23514';
        END IF;
    END IF;
    IF NEW.fence_readback IS NOT NULL AND NEW.fence_prepare_ids IS NOT NULL AND NOT NEW.fence_apply_issued THEN
        RAISE EXCEPTION 'Effect retention requires issued apply' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER gs_region_dispatch_apply_guard BEFORE INSERT OR UPDATE
    ON game_session_region_owner_transfer_item
    FOR EACH ROW EXECUTE FUNCTION preserve_gs_region_dispatch_apply();
-- [jooq ignore stop]

-- Runtime-family catalog registration
-- [jooq ignore start]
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
        ('1065.0.13','V1065.0.13__repair_frozen_required_member_projection.sql'),
        ('1065.0.14','V1065.0.14__seal_transfer_dispatch_preparation.sql');
$$;

INSERT INTO game_session_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT epoch,bytes,'sha256:'||encode(sha256(bytes),'hex') FROM (
    SELECT epoch,gs_runtime_family_catalog_bytes(epoch) AS bytes FROM (
        SELECT coalesce(max(catalog_epoch),0)+1 AS epoch FROM game_session_runtime_family_catalog_epoch
    ) next_epoch
) seal;
-- [jooq ignore stop]
